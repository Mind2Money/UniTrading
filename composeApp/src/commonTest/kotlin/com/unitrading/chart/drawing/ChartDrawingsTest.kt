package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.ChartLayerState
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.*

class ChartDrawingsTest {
    @Test fun hideAllRestoresEachCombinationWithoutChangingIndependentLayers() {
        val layers = ChartLayerState(initialHistory = true).apply { showOrders = false }
        val kinds = OverlayLayer.entries
        for (mask in 0 until (1 shl kinds.size) - 1) {
            val expected = kinds.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            for (kind in kinds) drawings.setHidden(kind, kind in expected)
            drawings.toggleHideAll()
            assertTrue(kinds.all(drawings::hidden))
            assertFalse(layers.positionsVisible(drawings))
            assertFalse(layers.ordersVisible(drawings))
            assertTrue(layers.showHistory)
            drawings.toggleHideAll()
            assertEquals(expected, kinds.filter(drawings::hidden))
            assertEquals(OverlayLayer.TRADING !in expected, layers.positionsVisible(drawings))
            assertFalse(layers.ordersVisible(drawings))
        }
    }

    @Test fun changingOneLayerDiscardsThePreviousHideAllSelection() {
        drawings.hideHistory = true
        drawings.toggleHideAll()
        drawings.hideDrawings = false
        assertFalse(drawings.allHidden)
        assertTrue(drawings.hideAlerts)
        drawings.hideDrawings = true
        drawings.toggleHideAll()
        assertFalse(drawings.anyHidden)

        val layers = ChartLayerState()
        drawings.hideTrading = true
        layers.toggles(drawings).first { it.label == "挂单" }.onToggle()
        assertFalse(drawings.hideTrading)
        assertTrue(layers.ordersVisible(drawings))
        assertFalse(layers.positionsVisible(drawings))
    }

    @Test fun replayScopesShareOnlyTheSelectedLayoutOrGlobalLibrary() = runTest {
        fun library() = DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined)
        val defaults = library(); val layout = library(); val global = library()
        val replayOne = ChartDrawings(library(), defaults, layout, global).apply { bind("MES") }
        val replayTwo = ChartDrawings(library(), defaults, layout, global).apply { bind("MES") }
        val otherLayout = ChartDrawings(library(), defaults, library(), global).apply { bind("MES") }
        val otherSymbol = ChartDrawings(library(), defaults, library(), global).apply { bind("NQ") }
        replayOne.addHorizontalLine(DrawingPoint(START, 40_000.0))
        val id = replayOne.drawings.single().id
        assertTrue(replayTwo.drawings.isEmpty()); assertTrue(otherLayout.drawings.isEmpty())
        assertTrue(replayOne.changeSyncScope(id, DrawingSyncScope.LAYOUT))
        assertEquals(id, replayTwo.drawings.single().id); assertTrue(otherLayout.drawings.isEmpty())
        assertTrue(replayOne.changeSyncScope(id, DrawingSyncScope.GLOBAL))
        assertEquals(id, replayTwo.drawings.single().id); assertEquals(id, otherLayout.drawings.single().id)
        assertTrue(otherSymbol.drawings.isEmpty())
        assertTrue(replayOne.changeSyncScope(id, DrawingSyncScope.LOCAL))
        assertTrue(replayTwo.drawings.isEmpty()); assertTrue(otherLayout.drawings.isEmpty())
    }

    @Test fun closingOneSplitChartKeepsTheOtherLayerHandlerConnected() {
        val first = Any()
        val second = Any()
        var handledBy = ""
        drawings.attachOrderHandler(first) { _, _ -> handledBy = "first" }
        drawings.attachOrderHandler(second) { _, _ -> handledBy = "second" }
        drawings.moveOrder("line", 1)
        assertEquals("second", handledBy)
        drawings.detachOrderHandler(second)
        drawings.moveOrder("line", 1)
        assertEquals("first", handledBy)
    }
    @Test fun overlappingDrawingsAreHitInTheSameOrderTheyArePainted() {
        drawings.addHorizontalLine(DrawingPoint(START, 39_500.0))
        drawings.addHorizontalLine(DrawingPoint(START, 39_500.0))
        val first = drawings.drawings.first().id
        val second = drawings.drawings.last().id
        drawings.select(null)
        val point = at(40, 39_500)
        drawings.frame(ctx) { if (it == first) 1L else 0L }
        assertEquals(first, assertIs<DrawingHit.Body>(drawings.hitAt(point, 6f, 6f)).drawing.id)
        drawings.frame(ctx) { if (it == second) 1L else 0L }
        assertEquals(second, assertIs<DrawingHit.Body>(drawings.hitAt(point, 6f, 6f)).drawing.id)
    }
    @Test fun favoriteToolsAreSharedWhileChartDrawingsStayIndependent() {
        val shared = DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined)
        val first = ChartDrawings(DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined), shared).apply { bind("MES") }
        val second = ChartDrawings(DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined), shared).apply { bind("MES") }
        first.toggleFavorite(DrawingTool.TREND_LINE)
        assertTrue(second.isFavorite(DrawingTool.TREND_LINE))
        second.favoritesBarVisible = false
        assertFalse(first.favoritesBarVisible)
        first.addHorizontalLine(DrawingPoint(START, 40_000.0))
        assertTrue(second.drawings.isEmpty())
    }
    private val ctx = testContext()
    private val store = MemorySnapshotStore()
    private val drawings = ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }
    private var clock = 10_000L

    private fun info(point: Offset, pressed: Boolean = true, ctrl: Boolean = false, shift: Boolean = false, touch: Boolean = false): PointerInfo {
        clock += 1000
        return PointerInfo(point, ctrl, shift, touch, pressed, clock)
    }
    private fun down(point: Offset, ctrl: Boolean = false, shift: Boolean = false, lines: Boolean = false) = drawings.pointerDown(info(point, ctrl = ctrl, shift = shift), ctx, emptyList()) { lines }
    private fun move(point: Offset, pressed: Boolean = false) = drawings.pointerMove(info(point, pressed = pressed), ctx, emptyList())
    private fun up(point: Offset, zoom: (Double, Double) -> Unit = { _, _ -> }) = drawings.pointerUp(info(point, pressed = false), ctx, emptyList(), zoom)
    private fun click(point: Offset, ctrl: Boolean = false) { down(point, ctrl = ctrl); up(point) }
    /** Renders a frame, so hit testing sees the current drawings. */
    private fun frame() = drawings.frame(ctx)

    private fun line(from: Offset, to: Offset, tool: DrawingTool = DrawingTool.TREND_LINE) { drawings.chooseTool(tool); click(from); move(to); click(to); frame() }

    @Test fun newChartCopiesDrawingsWithoutSharingLaterEdits() = kotlinx.coroutines.runBlocking {
        line(at(10, 39_000), at(30, 40_000))
        val target = ChartDrawings(MemorySnapshotStore(), Dispatchers.Unconfined).apply { bind("TEST") }
        target.copySymbolFrom(drawings, "TEST")
        assertEquals(drawings.drawings, target.drawings)
        drawings.remove(drawings.drawings.single().id)
        assertEquals(1, target.drawings.size)
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun twoClicksPlaceATrendLineAndDisarmTheTool() {
        drawings.chooseTool(DrawingTool.TREND_LINE)
        val a = at(10, 39_000)
        val b = at(30, 40_000)
        assertTrue(down(a))
        up(a)
        assertEquals(0, drawings.drawings.size, "the first click only starts it")
        move(b)
        assertEquals(c(b), drawings.draft!!.points[1], "the preview follows the mouse")
        assertTrue(down(b))
        up(b)
        assertEquals(1, drawings.drawings.size)
        assertEquals(listOf(c(a), c(b)), drawings.drawings[0].points)
        assertNull(drawings.tool)
        assertEquals(drawings.drawings[0].id, drawings.selectedId)
    }
    private fun c(point: Offset) = ctx.coords.pointAt(point)

    @Test fun lineEndpointsAndOuterSegmentsOnlySelect() {
        line(at(10, 39_500), at(80, 39_500))
        val id = drawings.selectedId
        click(at(10, 39_500))
        assertNull(drawings.inlineText)
        click(at(22, 39_500))
        assertEquals(id, drawings.selectedId)
        assertNull(drawings.inlineText)
        click(at(45, 39_500))
        assertEquals(id, assertNotNull(drawings.inlineText).source.id)
    }

    @Test fun circleFillAndCaptionAllowPanButStillOpenOnRelease() {
        line(at(40, 40_000), at(50, 40_000), DrawingTool.CIRCLE)
        val center = at(40, 40_000)
        assertFalse(down(center))
        assertFalse(move(center + Offset(30f, 0f), pressed = true))
        up(center)
        assertNull(drawings.inlineText)
        click(center)
        drawings.finishText(assertNotNull(drawings.inlineText), "中心")
        assertFalse(frame().scenes.single().hits(center, 4f))
    }

    @Test fun emptyRectangleHintAndCursorFollowTheActiveTarget() {
        line(at(10, 39_000), at(50, 41_000), DrawingTool.RECTANGLE)
        fun hover(point: Offset) = drawings.pointerHover(info(point, pressed = false), ctx, emptyList())
        hover(at(30, 40_000))
        assertTrue(assertNotNull(frame().hint).text.contains("添加文字"))
        hover(at(23, 39_000))
        assertNull(frame().hint)
        assertEquals(PointerShape.MOVE, drawings.pointerShape)
        hover(at(30, 39_000))
        assertEquals(PointerShape.NS, drawings.pointerShape)
        hover(at(10, 40_000))
        assertEquals(PointerShape.EW, drawings.pointerShape)
        hover(at(10, 39_000))
        assertEquals(PointerShape.NESW, drawings.pointerShape)
        drawings.pointerExit()
        assertNull(drawings.pointerShape)
    }

    @Test fun allNineCaptionPositionsRespectInsetsAndStayClickable() {
        line(at(10, 39_000), at(60, 41_000), DrawingTool.RECTANGLE)
        val original = drawings.drawings.single()
        val centers = mutableSetOf<Offset>()
        for (i in 0..8) {
            drawings.update(original.copy(text = "区域", style = original.style.copy(captionSlot = i, captionInset = 12,
                captionBackground = "#CCFFEE", captionWrap = false)))
            val scene = frame().scenes.single()
            val text = scene.parts.filterIsInstance<TextPart>().single()
            assertNotNull(text.background)
            assertNull(text.maxWidth)
            assertTrue(centers.add(text.box.center))
            if (i % 3 == 0) assertEquals(at(10, 39_000).x + 12, text.box.left, .01f)
            if (i / 3 == 2) assertEquals(at(10, 39_000).y - 12, text.box.bottom, .01f)
            click(text.box.center)
            drawings.finishText(assertNotNull(drawings.inlineText), null)
        }
    }

    @Test fun zoneDataIgnoresExtensionAndDoesNotChangeEditableText() {
        line(at(60, 41_000), at(20, 40_000), DrawingTool.RECTANGLE)
        val d = drawings.drawings.single()
        assertTrue(zoneValues(d, ctx).isEmpty())
        val fields = zoneOptions.keys.toSet()
        val full = d.copy(style = d.style.copy(zoneFields = fields, extendLeft = true, extendRight = true))
        val values = zoneValues(full, ctx)
        assertEquals(7, values.size)
        assertTrue("40 Tick" in values)
        assertTrue("41 根K线" in values)
        assertEquals(values, zoneValues(full.copy(points = full.points.reversed()), ctx))
        drawings.update(full)
        frame()
        click(at(50, 40_500))
        assertEquals("", assertNotNull(drawings.inlineText).initialText)
    }

    @Test fun aSingleTickZoneShowsAnExactMidpointAndKeepsCenterEntryAfterRealignment() {
        line(at(10, 39_000), at(50, 41_000), DrawingTool.RECTANGLE)
        val d = drawings.drawings.single()
        val style = d.style.copy(captionSlot = 0, zoneFields = setOf("mid"))
        assertEquals("中 400.125", zoneValues(d.copy(style = style, points = listOf(c(at(10, 40_000)), c(at(50, 40_025)))), ctx).single())
        drawings.update(d.copy(style = style))
        frame()
        click(at(30, 40_000))
        assertNotNull(drawings.inlineText)
    }

    @Test fun presetsPersistAndApplyInOneUndoStep() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        val before = drawings.selected
        val preset = ZonePreset("观察", "#FFA500", "等待", 30)
        drawings.setPreset(0, preset)
        drawings.applyPreset(preset)
        val next = assertNotNull(drawings.selected)
        assertEquals(.3f, next.style.fillAlpha, .001f)
        assertEquals("等待", next.text)
        assertEquals(preset, ChartDrawings(store, Dispatchers.Unconfined).presets.first())
        drawings.undo()
        assertEquals(before, drawings.selected)
    }

    @Test fun pastePreviewNeverCommitsUntilPlacedAndEscapeIsLossless() {
        line(at(10, 39_000), at(30, 40_000))
        val original = drawings.drawings.single()
        val target = at(45, 39_500)
        drawings.copySelected()
        drawings.paste()
        move(target)
        assertEquals(c(target), frame().placement.single().drawing.points.first())
        assertEquals(listOf(original), drawings.drawings)
        assertTrue(drawings.escape())
        assertTrue(frame().placement.isEmpty())
        drawings.paste()
        click(target)
        assertEquals(2, drawings.drawings.size)
        assertEquals(c(target), drawings.drawings.last().points.first())
        drawings.undo()
        assertEquals(listOf(original), drawings.drawings)
    }

    @Test fun cancellingDragRestoresGeometryAndCtrlCopy() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        val before = drawings.drawings
        for (ctrl in listOf(false, true)) {
            frame()
            down(at(20, 39_000), ctrl = ctrl)
            move(at(20, 39_500), pressed = true)
            assertNotEquals(before, drawings.drawings)
            assertTrue(drawings.escape())
            up(at(20, 39_500))
            assertEquals(before, drawings.drawings)
        }
        drawings.undo()
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun selectingAnOverlappingDrawingCyclesWithoutChangingLayers() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        val original = drawings.drawings
        click(at(20, 39_000))
        assertEquals(original.last().id, drawings.selectedId)
        drawings.cycleSelection()
        assertEquals(original.first().id, drawings.selectedId)
        drawings.cycleSelection()
        assertEquals(original.last().id, drawings.selectedId)
        assertEquals(original, drawings.drawings)
    }

    @Test fun aGroupDragsAndCopiesAsOneUndoableSelection() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        line(at(10, 41_000), at(50, 41_000))
        drawings.toggleMultiMode()
        click(at(17, 39_000))
        assertEquals(2, drawings.selection.size)
        drawings.groupSelection(true)
        val grouped = drawings.drawings
        val group = assertNotNull(grouped.first().groupId)
        assertEquals(group, grouped.last().groupId)
        frame()
        down(at(17, 39_000))
        move(at(22, 39_000), pressed = true)
        up(at(22, 39_000))
        assertTrue(drawings.drawings.all { it.points.first().timeMs == START + 15 * HOUR })
        drawings.undo()
        assertEquals(grouped, drawings.drawings)
        drawings.duplicateSelection()
        click(at(25, 39_000))
        val clones = drawings.drawings.drop(2)
        assertEquals(2, clones.size)
        assertEquals(clones.first().groupId, clones.last().groupId)
        assertNotEquals(group, clones.first().groupId)
        drawings.groupSelection(false)
        assertTrue(drawings.drawings.drop(2).all { it.groupId == null })
        assertTrue(drawings.drawings.take(2).all { it.groupId == group })
    }

    @Test fun aGroupLocksHidesAndDeletesTogether() {
        repeat(2) { drawings.addHorizontalLine(c(at(40, 40_000 + 200L * it))) }
        val ids = drawings.drawings.map { it.id }.toSet()
        drawings.selectMany(ids)
        drawings.groupSelection(true)
        drawings.toggleLock(ids.first())
        assertTrue(drawings.drawings.all { it.locked })
        drawings.removeSelected()
        assertEquals(2, drawings.drawings.size)
        drawings.toggleLock(ids.first())
        drawings.hide(ids.first())
        assertTrue(frame().scenes.isEmpty())
        drawings.setGroupHidden(ids.last(), false)
        assertEquals(2, frame().scenes.size)
        drawings.remove(ids.last())
        assertTrue(drawings.drawings.isEmpty())
        drawings.undo()
        assertEquals(2, frame().scenes.size)
    }

    @Test fun lockedDrawingRejectsEditingEvenThroughMenuAndStaleField() {
        drawings.addHorizontalLine(c(at(40, 40_000)))
        val d = drawings.drawings.single()
        drawings.openText(d.id)
        val edit = assertNotNull(drawings.inlineText)
        drawings.toggleLock(d.id)
        drawings.finishText(edit, "unexpected")
        drawings.openText(d.id)
        assertNull(drawings.inlineText)
        drawings.preview(d.copy(text = "preview"))
        drawings.update(d.copy(text = "new"))
        assertEquals(d.copy(locked = true), drawings.drawings.single())
        drawings.openSettings(d.id)
        assertEquals(d.id, drawings.settingsId)
    }

    @Test fun peekAndSnapAreTransient() {
        drawings.addHorizontalLine(c(at(40, 40_000)))
        drawings.peek = true
        assertTrue(frame().scenes.isEmpty())
        drawings.peek = false
        assertEquals(1, frame().scenes.size)
        drawings.magnet = MagnetMode.STRONG
        drawings.chooseTool(DrawingTool.TREND_LINE)
        drawings.pointerHover(info(at(20, 40_154), pressed = false), ctx, emptyList())
        assertTrue(assertNotNull(frame().hint).text.contains("高"))
        drawings.cancelTool()
        assertNull(frame().hint)
    }

    @Test fun undoAndRedoStillWorkWithoutWritingVersionFiles() = runTest {
        repeat(2) { drawings.addHorizontalLine(c(at(40, 40_000 + 200L * it))) }
        drawings.assignFolder(drawings.drawings.map { it.id }.toSet(), "日线分析")
        val before = drawings.drawings
        drawings.removeAllDrawings()
        assertTrue(drawings.drawings.isEmpty())
        drawings.undo()
        assertEquals(before, drawings.drawings)
        drawings.redo()
        assertTrue(drawings.drawings.isEmpty())
        drawings.undo()
        assertTrue(drawings.flush())
        assertNull(store.read("chart-drawing-revisions-v1"))
        val next = ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }
        assertEquals(before, next.drawings)
    }

    @Test fun previousVersionFileIsLeftUntouched() = runTest {
        val key = "chart-drawing-revisions-v1"
        store.write(key, "old-file")
        val next = ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }
        next.addHorizontalLine(c(at(40, 40_000)))
        assertTrue(next.flush())
        assertEquals("old-file", store.read(key))
    }

    @Test fun peekRestoresOnlyPreviouslyVisibleDrawingsAndLeavesUndoAlone() {
        repeat(2) { drawings.addHorizontalLine(c(at(40, 40_000 + 200L * it))) }
        drawings.hide(drawings.drawings.first().id)
        val before = drawings.drawings
        assertEquals(1, frame().scenes.size)
        drawings.peek = true
        assertTrue(frame().scenes.isEmpty())
        drawings.peek = false
        assertEquals(before, drawings.drawings)
        assertEquals(1, frame().scenes.size)
        drawings.undo()
        assertEquals(2, frame().scenes.size)
    }

    @Test fun pressDragReleaseDrawsTwoAnchorsInOneMotion() {
        drawings.chooseTool(DrawingTool.RECTANGLE)
        val a = at(10, 39_000)
        val b = at(30, 40_000)
        down(a)
        move(b, pressed = true)
        up(b)
        assertEquals(1, drawings.drawings.size)
        assertEquals(c(b), drawings.drawings[0].points[1])
    }

    @Test fun aSelectedRectangleOnlyMovesFromItsBorder() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        val original = drawings.drawings.single()
        drawings.update(original.copy(text = "区域", style = original.style.copy(showMiddle = true)))
        frame()
        val center = at(30, 39_500)
        assertFalse(down(center))
        assertNull(drawings.selectedId)
        assertFalse(move(at(35, 39_600), pressed = true))
        up(at(35, 39_600))
        assertEquals(original.points, drawings.drawings.single().points)
        assertFalse(drawings.openMenuAt(center, ctx) { false })
        val edge = at(20, 40_000)
        assertTrue(down(edge))
        assertEquals(original.id, drawings.selectedId)
        val next = at(25, 40_000)
        assertTrue(move(next, pressed = true))
        up(next)
        assertEquals(listOf(c(at(15, 39_000)), c(at(55, 40_000))), drawings.drawings.single().points)
    }

    @Test fun rectangleOpensOnCenterReleaseAndNeverOnADragOrBorderClick() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        val original = drawings.drawings.single()
        val center = at(30, 39_500)
        drawings.pointerHover(info(center, pressed = false), ctx, emptyList())
        assertTrue(drawings.overCaption)
        assertFalse(down(center), "the down event stays available for panning")
        assertNull(drawings.inlineText)
        assertTrue(up(center))
        val edit = assertNotNull(drawings.inlineText)
        assertEquals(original.id, edit.source.id)
        assertNull(drawings.settingsId)
        drawings.finishText(edit, "测试区")
        frame()
        assertFalse(down(center))
        assertFalse(move(center + Offset(45f, 0f), pressed = true))
        assertFalse(up(center), "a drag returning to its start must not open an editor")
        assertNull(drawings.inlineText)
        click(at(14, 39_500))
        assertNull(drawings.inlineText)
        click(at(17, 40_000))
        assertEquals(original.id, drawings.selectedId)
        assertNull(drawings.inlineText)
        assertEquals(original.points, drawings.drawings.single().points)
        click(center)
        val second = assertNotNull(drawings.inlineText)
        assertEquals("测试区", second.initialText)
        drawings.finishText(second, null)
        assertEquals("测试区", drawings.drawings.single().text)
    }

    @Test fun centerTapHonorsLocksOrderLinesTouchCancellationAndStacking() {
        val a = at(15, 39_000)
        val b = at(55, 41_000)
        val center = mid(a, b)
        line(a, b, DrawingTool.RECTANGLE)
        line(a, b, DrawingTool.RECTANGLE)
        val first = drawings.drawings.first().id
        drawings.frame(ctx) { if (it == first) 10L else 0L }
        assertFalse(down(center, lines = true))
        assertFalse(up(center))
        assertNull(drawings.inlineText)
        drawings.lockDrawings = true
        click(center)
        assertNull(drawings.inlineText)
        drawings.lockDrawings = false
        click(center, ctrl = true)
        assertNull(drawings.inlineText)
        down(center)
        drawings.cancelPointerGesture()
        assertFalse(up(center))
        assertNull(drawings.inlineText)
        assertFalse(drawings.pointerDown(info(center, touch = true), ctx, emptyList()) { false })
        assertTrue(drawings.pointerUp(info(center, pressed = false, touch = true), ctx, emptyList()) { _, _ -> })
        assertEquals(first, assertNotNull(drawings.inlineText).source.id)
    }

    @Test fun everyCaptionCanBeEditedByClickingItsPaintedLocation() {
        val points = listOf(c(at(35, 39_500)), c(at(65, 40_100)), c(at(54, 39_000)))
        drawings.addHorizontalLine(points.first())
        val id = drawings.drawings.single().id
        for (tool in DrawingTool.entries.filter { it.hasText }) {
            val shape = newDrawing(tool, id, points.take(tool.anchors)).copy(text = "标注", link = "kept")
            drawings.update(shape)
            drawings.select(id)
            val scene = frame().scenes.single()
            val caption = assertNotNull(scene.captionBox, tool.name)
            assertTrue(scene.parts.filterIsInstance<TextPart>().any { it.text.contains("标注") }, tool.name)
            click(caption.center)
            val edit = assertNotNull(drawings.inlineText, tool.name)
            assertFalse(edit.isNew)
            assertNull(drawings.settingsId)
            assertTrue(frame().scenes.single().parts.filterIsInstance<TextPart>().none { it.text.contains("标注") }, tool.name)
            drawings.finishText(edit, "替换")
            assertEquals(shape.copy(text = "替换"), drawings.drawings.single(), tool.name)
        }
    }

    @Test fun everyPromptedAnnotationStartsInlineAndCommitsOnlyOnce() {
        for (tool in DrawingTool.entries.filter { it.promptsForText }) {
            drawings.chooseTool(tool)
            click(at(28, 39_500))
            if (tool.anchors == 2) click(at(69, 40_000))
            val edit = assertNotNull(drawings.inlineText, tool.name)
            assertTrue(edit.isNew)
            assertTrue(drawings.drawings.isEmpty())
            assertNull(drawings.settingsId)
            drawings.finishText(edit, "第一行\n第二行")
            assertEquals("第一行\n第二行", drawings.drawings.single().text)
            drawings.undo()
            assertTrue(drawings.drawings.isEmpty())
            drawings.chooseTool(tool)
            click(at(28, 39_500))
            if (tool.anchors == 2) click(at(69, 40_000))
            drawings.finishText(assertNotNull(drawings.inlineText), null)
            assertTrue(drawings.drawings.isEmpty())
        }
    }

    @Test fun linesAcceptSingleClicksButDragsStillMoveThem() {
        val start = at(15, 39_000)
        val end = at(55, 41_000)
        line(start, end)
        val center = mid(start, end)
        click(center)
        drawings.finishText(assertNotNull(drawings.inlineText), "趋势")
        frame()
        down(center)
        move(center + Offset(30f, 0f), pressed = true)
        up(center + Offset(30f, 0f))
        assertNull(drawings.inlineText)
        assertEquals("趋势", drawings.drawings.single().text)
        assertNotEquals(c(start), drawings.drawings.single().points.first())
    }

    @Test fun tableCellsUseTheirMeasuredBoundsAndOnlyCommitOneCell() {
        drawings.chooseTool(DrawingTool.TABLE)
        click(at(10, 40_500))
        val original = drawings.drawings.single()
        val key = DrawingCell(1, 1)
        val box = frame().scenes.single().cells.getValue(key)
        click(box.center)
        val edit = assertNotNull(drawings.inlineText)
        assertEquals(key, edit.cell)
        assertEquals("", edit.initialText)
        drawings.finishText(edit, "A long string expands the second column")
        val changed = drawings.drawings.single()
        assertEquals(1, changed.table.flatten().count { it.isNotBlank() })
        val wider = frame().scenes.single().cells.getValue(key)
        assertTrue(wider.width > box.width)
        click(wider.center)
        val next = assertNotNull(drawings.inlineText)
        assertEquals(changed.table[1][1], next.initialText)
        assertTrue(frame().scenes.single().parts.none { it is TextPart })
        drawings.finishText(next, "")
        assertEquals(original, drawings.drawings.single())
        drawings.undo()
        assertEquals(changed, drawings.drawings.single())
    }

    @Test fun rectangleTextEditsKeepTheOutlineAndSaveAsOneChange() {
        line(at(10, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        val original = drawings.drawings.single()
        drawings.openText(original.id)
        val edit = assertNotNull(drawings.inlineText)
        assertEquals(8, frame().scenes.single().handles.size)
        drawings.finishText(edit, "支撑区域")
        val captioned = original.copy(text = "支撑区域")
        assertEquals(captioned.text, frame().scenes.single().parts.filterIsInstance<TextPart>().single().text)
        assertEquals(captioned, ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }.drawings.single())
        drawings.openText(original.id)
        assertTrue(frame().scenes.single().parts.none { it is TextPart })
        drawings.finishText(assertNotNull(drawings.inlineText), null)
        assertEquals(captioned, drawings.drawings.single())
        drawings.undo()
        assertEquals(original, drawings.drawings.single())
        drawings.redo()
        assertEquals(captioned, drawings.drawings.single())
        drawings.openText(original.id)
        drawings.finishText(assertNotNull(drawings.inlineText), "")
        assertEquals(original, drawings.drawings.single())
    }

    @Test fun threePointToolsTakeThreeClicks() {
        drawings.chooseTool(DrawingTool.PARALLEL_CHANNEL)
        click(at(10, 39_000)); click(at(30, 40_000))
        assertEquals(0, drawings.drawings.size)
        assertNotNull(drawings.draft)
        click(at(20, 39_000))
        assertEquals(3, drawings.drawings.single().points.size)
    }

    @Test fun oneClickToolsFinishAtOnceAndPositionsGetTheirLevels() {
        drawings.chooseTool(DrawingTool.HORIZONTAL_LINE)
        click(at(50, 39_500))
        assertEquals(1, drawings.drawings.single().points.size)
        drawings.chooseTool(DrawingTool.LONG_POSITION)
        click(at(50, 39_500))
        assertEquals(4, drawings.drawings.last().points.size)
    }

    @Test fun draggingThePositionEntryLineRefreshesTheDrawingAndOrderPreviewTogether() {
        for (tool in listOf(DrawingTool.LONG_POSITION, DrawingTool.SHORT_POSITION)) {
            drawings.chooseTool(tool)
            click(at(10, 40_000))
            val original = assertNotNull(drawings.selected)
            frame()
            val entry = at(22, 40_000)
            val body = at(22, 40_150)
            val target = at(25, 40_100)
            clock += 1000
            assertTrue(drawings.pointerDown(PointerInfo(body, false, false, false, true, clock), ctx, emptyList()) { false })
            drawings.pointerUp(PointerInfo(body, false, false, false, false, clock + 10), ctx, emptyList()) { _, _ -> }
            assertTrue(drawings.pointerDown(PointerInfo(entry, false, false, false, true, clock + 80), ctx, emptyList()) { true })
            assertTrue(move(target, pressed = true))
            assertTrue(up(target))

            val moved = assertNotNull(drawings.selected)
            assertEquals(original.points[0].timeMs, moved.points[0].timeMs)
            assertEquals(40_100.0, moved.points[0].price)
            assertEquals(original.points.drop(2), moved.points.drop(2))
            fun positionLabels(drawing: Drawing) = buildScene(drawing, ctx).parts.filterIsInstance<TextPart>().map { it.text }
            assertNotEquals(positionLabels(original), positionLabels(moved))
            val quote = Quote(40_000, 40_025, START)
            val initialOrder = positionDrawingOrder(original, testInstrument, quote)
            val updatedOrder = positionDrawingOrder(moved, testInstrument, quote)
            assertEquals(40_100L, updatedOrder.entryPrice)
            assertEquals(initialOrder.stopLoss, updatedOrder.stopLoss)
            assertEquals(initialOrder.takeProfit, updatedOrder.takeProfit)
            assertNotEquals(initialOrder.lotsHundredths, updatedOrder.lotsHundredths)
            drawings.undo()
            assertEquals(original, drawings.drawings.single())
            drawings.remove(original.id)
        }
    }

    @Test fun keepDrawingStaysArmed() {
        drawings.keepDrawing = true
        drawings.chooseTool(DrawingTool.VERTICAL_LINE)
        click(at(10, 39_000)); click(at(20, 39_000))
        assertEquals(2, drawings.drawings.size)
        assertEquals(DrawingTool.VERTICAL_LINE, drawings.tool)
        assertTrue(drawings.escape())
        assertNull(drawings.tool)
    }

    @Test fun anOpenPathEndsOnDoubleClickWithoutItsRubberBand() {
        drawings.chooseTool(DrawingTool.PATH)
        click(at(10, 39_000)); click(at(20, 40_000)); click(at(30, 39_000))
        assertEquals(0, drawings.drawings.size)
        val end = at(40, 40_000)
        drawings.pointerDown(PointerInfo(end, false, false, false, true, 50_000), ctx, emptyList()) { false }
        drawings.pointerUp(PointerInfo(end, false, false, false, false, 50_010), ctx, emptyList()) { _, _ -> }
        drawings.pointerDown(PointerInfo(end, false, false, false, true, 50_100), ctx, emptyList()) { false }
        assertEquals(4, drawings.drawings.single().points.size)
    }

    @Test fun rightClickSavesOnlyConfirmedPathVerticesAndCanBeUndone() {
        val vertices = listOf(at(10, 39_000), at(20, 40_000), at(30, 39_000))
        drawings.chooseTool(DrawingTool.PATH)
        vertices.forEach { click(it) }
        move(at(45, 41_000))
        assertTrue(drawings.openMenuAt(at(46, 41_000), ctx) { false })
        assertNull(drawings.draft)
        assertNull(drawings.tool)
        assertNull(drawings.menuAt)
        val path = drawings.drawings.single()
        assertEquals(path.id, drawings.selectedId)
        assertEquals(vertices.map { c(it) }, path.points)
        assertEquals(path, ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }.drawings.single())
        drawings.undo()
        assertTrue(drawings.drawings.isEmpty())
        drawings.redo()
        assertEquals(path, drawings.drawings.single())
    }

    @Test fun oneVertexRightClickAndEscapeBothCancelThePath() {
        drawings.chooseTool(DrawingTool.PATH)
        click(at(10, 39_000))
        assertTrue(drawings.openMenuAt(at(20, 40_000), ctx) { false })
        assertNull(drawings.draft)
        assertNull(drawings.tool)
        drawings.chooseTool(DrawingTool.PATH)
        click(at(10, 39_000)); click(at(20, 40_000))
        assertTrue(drawings.escape())
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun aPolylineClosesOnItsFirstPoint() {
        drawings.chooseTool(DrawingTool.POLYLINE)
        val first = at(10, 39_000)
        click(first); click(at(20, 40_000)); click(at(30, 39_000))
        click(first + Offset(2f, 2f))
        val shape = drawings.drawings.single()
        assertEquals(3, shape.points.size)
        assertEquals(1.0, shape.param("closed"))
    }

    @Test fun enterFinishesAnOpenTool() {
        drawings.chooseTool(DrawingTool.GHOST_FEED)
        click(at(10, 39_000)); click(at(20, 40_000))
        assertTrue(drawings.finishOpen(ctx))
        assertEquals(2, drawings.drawings.single().points.size)
    }

    @Test fun aFreehandStrokeKeepsItsSamples() {
        drawings.chooseTool(DrawingTool.BRUSH)
        down(at(10, 39_000))
        (11..20).forEach { move(at(it, 39_000 + it * 10L), pressed = true) }
        up(at(20, 39_200))
        assertTrue(drawings.drawings.single().points.size >= 10)
    }

    @Test fun freeTextDragsSetWidthWithoutChangingAnchorsOrFont() {
        for (tool in listOf(DrawingTool.TEXT, DrawingTool.TEXT_BOX, DrawingTool.ANCHORED_TEXT)) {
            val start = Offset(185f, 140f)
            val end = start + Offset(260f, 55f)
            drawings.chooseTool(tool)
            assertTrue(down(start))
            assertNull(drawings.inlineText)
            assertTrue(move(end, pressed = true))
            assertEquals(260.0, frame().draft?.drawing?.textWidth)
            assertTrue(up(end))
            val edit = assertNotNull(drawings.inlineText)
            assertTrue(drawings.drawings.isEmpty())
            drawings.finishText(edit, "缺口是背景的核心！\n等待确认")
            val original = drawings.drawings.single()
            val scene = frame().scenes.single()
            val box = assertNotNull(scene.captionBox)
            assertEquals(260f, box.width)
            assertEquals(start.x, box.left, .01f)
            assertEquals(start.y, box.top, .01f)
            val handle = scene.handles.single()
            assertEquals(Offset(box.right, box.center.y), handle.position)
            drawings.pointerHover(info(handle.position, pressed = false), ctx, emptyList())
            assertEquals(PointerShape.EW, drawings.pointerShape)
            assertTrue(down(handle.position))
            val target = handle.position - Offset(150f, 30f)
            move(target, pressed = true)
            up(target)
            assertNull(drawings.inlineText)
            assertEquals(original.withTextWidth(110.0), drawings.drawings.single())
            drawings.undo()
            assertEquals(original, drawings.drawings.single())
            drawings.redo()
            assertEquals(original.withTextWidth(110.0), drawings.drawings.single())
            val resized = assertNotNull(frame().scenes.single().captionBox)
            assertEquals(110f, resized.width)
            assertEquals(box.topLeft, resized.topLeft)
            val point = resized.center
            assertTrue(down(point))
            val moved = point + Offset(65f, 32f)
            move(moved, pressed = true)
            up(moved)
            val result = assertNotNull(frame().scenes.single().captionBox)
            assertEquals(moved.x, result.center.x, .01f)
            assertEquals(moved.y, result.center.y, .01f)
            drawings.undo()
            drawings.undo()
            drawings.undo()
            assertTrue(drawings.drawings.isEmpty())
        }
    }

    @Test fun screenTextStaysInThePricePaneAcrossZoomScrollAndNewBars() = runTest {
        val start = Offset(600f, 110f)
        drawings.chooseTool(DrawingTool.ANCHORED_TEXT)
        click(start)
        val edit = assertNotNull(drawings.inlineText)
        edit.resizedWidth = 240.0
        drawings.finishText(edit, "计划\n等待")
        val original = drawings.drawings.single()
        val style = original.style.copy(textBorder = true, paragraph = DrawingParagraph(DrawingFont.MONO, ParagraphAlign.RIGHT))
        drawings.update(original.copy(style = style))
        val result = drawings.drawings.single()
        val scene = frame().scenes.single()
        assertTrue(scene.marks.isEmpty())
        val initial = assertNotNull(scene.captionBox)
        val changed = testContext(candles = testCandles(173), viewport = com.unitrading.chart.ChartViewport(25.0, 9.0))
        assertEquals(initial, buildScene(result, changed).captionBox)
        assertNotEquals(initial, buildScene(result.copy(tool = DrawingTool.TEXT), changed).captionBox)
        val plot = androidx.compose.ui.geometry.Rect(40f, 20f, 840f, 320f)
        val smaller = assertNotNull(buildScene(result, testContext(plot = plot)).captionBox)
        assertEquals(40f + .6f * plot.width, smaller.left, .01f)
        assertEquals(20f + .22f * plot.height, smaller.top, .01f)
        val narrow = assertNotNull(buildScene(result, testContext(plot = androidx.compose.ui.geometry.Rect(20f, 0f, 155f, 200f))).captionBox)
        assertTrue(narrow.left >= 20f && narrow.right <= 155f)
        assertEquals(initial, buildScene(result, ctx).captionBox)
        assertTrue(drawings.flush())
        val loaded = ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }
        assertEquals(result, loaded.drawings.single())
        assertEquals(initial, loaded.frame(ctx).scenes.single().captionBox)
        drawings.select(result.id)
        drawings.copySelected()
        drawings.paste()
        click(Offset(138f, 165f))
        val pasted = drawings.drawings.last()
        assertEquals(2, drawings.drawings.size)
        assertEquals(240.0, pasted.textWidth)
        assertEquals(style, pasted.style)
        val copy = assertNotNull(buildScene(pasted, ctx).captionBox)
        assertEquals(138f, copy.left, .01f)
        assertEquals(165f, copy.top, .01f)
        drawings.undo()
        assertEquals(result, drawings.drawings.single())
    }

    @Test fun textGripCancelsCleanlyAndHonorsLocksAndSelection() {
        drawings.chooseTool(DrawingTool.TEXT_BOX)
        val origin = Offset(432f, 166f)
        val end = Offset(202f, 144f)
        down(origin)
        move(end, pressed = true)
        up(end)
        val edit = assertNotNull(drawings.inlineText)
        drawings.finishText(edit, "A\nB")
        val d = drawings.drawings.single()
        assertEquals(230.0, d.textWidth)
        val scene = frame().scenes.single()
        assertEquals(202f, assertNotNull(scene.captionBox).left, .01f)
        val grip = scene.handles.single().position
        down(grip)
        move(grip - Offset(90f, 12f), pressed = true)
        assertEquals(140.0, drawings.drawings.single().textWidth)
        drawings.cancelPointerGesture()
        assertEquals(d, drawings.drawings.single())
        drawings.openText(d.id)
        val next = assertNotNull(drawings.inlineText)
        next.resizedWidth = 500.0
        drawings.finishText(next, null)
        assertEquals(d, drawings.drawings.single())
        drawings.toggleLock(d.id)
        frame()
        assertFalse(down(grip))
        move(grip + Offset(35f, 0f), pressed = true)
        up(grip)
        assertEquals(d.copy(locked = true), drawings.drawings.single())
        assertNull(drawings.inlineText)
    }

    @Test fun textTemplatesRetainGeometryAndPreserveParagraphs() {
        val style = DrawingParagraph(DrawingFont.SERIF, ParagraphAlign.CENTER)
        val a = newDrawing(DrawingTool.TEXT, "a", listOf(c(at(10, 40_000)))).copy(
            text = "一\n二", style = DrawingStyle(paragraph = style))
        val preset = CaptionTemplate.from(a)
        val b = newDrawing(DrawingTool.ANCHORED_TEXT, "b", listOf(c(at(25, 40_000))))
            .pinText(Offset(570f, 120f), ctx.coords.plot).withTextWidth(240.0)
        assertEquals(b.copy(text = a.text), preset.applyTo(b, CaptionMode.CONTENT))
        for (mode in listOf(CaptionMode.FORMATTED, CaptionMode.FULL)) {
            val applied = preset.applyTo(b, mode)
            assertEquals(b.params, applied.params)
            assertEquals(style, applied.style.paragraph)
            assertEquals(a.text, applied.text)
        }
        assertTrue(DrawingDefaults.of(b).params.isEmpty())
    }

    @Test fun cancelledOrBlankInlineTextIsNeverRecorded() {
        for (text in listOf(null, "   ")) {
            drawings.chooseTool(DrawingTool.TEXT)
            click(at(10, 39_000))
            val edit = assertNotNull(drawings.inlineText)
            assertNull(drawings.settingsId)
            assertTrue(drawings.drawings.isEmpty())
            drawings.finishText(edit, text)
            assertFalse(drawings.canUndo)
            assertTrue(drawings.drawings.isEmpty())
        }
    }

    @Test fun inlineTextIsOneUndoStepAndCannotLeakToAnotherSymbol() {
        drawings.chooseTool(DrawingTool.TEXT)
        click(at(10, 39_000))
        val first = assertNotNull(drawings.inlineText)
        drawings.finishText(first, "A")
        val id = drawings.drawings.single().id
        drawings.openText(id)
        val next = assertNotNull(drawings.inlineText)
        drawings.finishText(first, "stale")
        assertSame(next, drawings.inlineText)
        drawings.finishText(next, "B")
        assertEquals("B", drawings.drawings.single().text)
        drawings.undo()
        assertEquals("A", drawings.drawings.single().text)
        drawings.undo()
        assertTrue(drawings.drawings.isEmpty())
        drawings.redo()
        drawings.openText(id)
        val old = assertNotNull(drawings.inlineText)
        drawings.bind("another")
        drawings.finishText(old, "stale")
        assertNull(drawings.inlineText)
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun measureLeavesAReadoutThatTheNextClickClears() {
        drawings.chooseTool(DrawingTool.MEASURE)
        click(at(10, 39_000)); click(at(30, 40_000))
        assertTrue(drawings.drawings.isEmpty())
        assertNotNull(drawings.measured)
        assertFalse(down(at(60, 39_000)))
        assertNull(drawings.measured)
    }

    @Test fun shiftStartsAMeasurement() {
        val a = at(10, 39_000)
        assertTrue(down(a, shift = true))
        up(a)
        assertEquals(DrawingTool.MEASURE, drawings.tool)
    }

    @Test fun shiftChoosesTheClosestOfEightScreenDirectionsForEachLineTool() {
        val origin = at(50, 40_000)
        fun vector(degrees: Double): Offset {
            val angle = degrees * PI / 180
            return Offset(cos(angle).toFloat(), -sin(angle).toFloat()) * 140f
        }
        for (tool in listOf(DrawingTool.TREND_LINE, DrawingTool.RAY, DrawingTool.INFO_LINE, DrawingTool.EXTENDED_LINE)) {
            for (degrees in 0 until 360 step 45) {
                drawings.chooseTool(tool)
                click(origin)
                val pointer = origin + vector(degrees + 22.4)
                drawings.pointerHover(info(pointer, pressed = false, shift = true), ctx, emptyList())
                val preview = drawings.draft!!.points
                val end = ctx.coords.offset(preview.last())
                assertTrue(distance(origin + vector(degrees.toDouble()), end) < .01f, "$tool at $degrees°")
                if (tool == DrawingTool.INFO_LINE) {
                    val labels = frame().draft!!.parts.filterIsInstance<TextPart>()
                    assertTrue(labels.any { it.text.endsWith("∠ $degrees°") })
                }
                down(pointer, shift = true)
                up(pointer)
                assertEquals(preview, drawings.drawings.last().points)
            }
        }
    }

    @Test fun shiftLocksUntilReleasedAndCanRelockWithoutMovingTheMouse() {
        val origin = at(50, 40_000)
        val right = origin + Offset(150f, -50f)
        val up = origin + Offset(20f, -175f)
        drawings.chooseTool(DrawingTool.RAY)
        click(origin)
        move(right)
        drawings.lineShiftChanged(true, ctx) { emptyList() }
        assertEquals(c(origin).price, drawings.draft!!.points.last().price)
        drawings.pointerHover(info(up, pressed = false, shift = true), ctx, emptyList())
        assertEquals(c(origin).price, drawings.draft!!.points.last().price)
        drawings.lineShiftChanged(false, ctx) { emptyList() }
        assertEquals(DrawingPoint(c(up).timeMs, 41_400.0), drawings.draft!!.points.last())
        drawings.lineShiftChanged(true, ctx) { emptyList() }
        assertEquals(c(origin).timeMs, drawings.draft!!.points.last().timeMs)
        assertTrue(drawings.escape())
        line(origin, right)
        assertEquals(DrawingPoint(c(right).timeMs, 40_400.0), drawings.drawings.single().points.last())
    }

    @Test fun shiftDragAndEndpointEditingUseTheSameConstraintAndUndo() {
        val a = at(30, 40_000)
        val b = a + Offset(100f, 65f)
        drawings.chooseTool(DrawingTool.INFO_LINE)
        down(a, shift = true)
        drawings.pointerMove(info(b, shift = true), ctx, emptyList())
        val preview = drawings.draft!!.points
        drawings.pointerUp(info(b, pressed = false, shift = true), ctx, emptyList()) { _, _ -> }
        assertEquals(preview, drawings.drawings.single().points)
        val end = ctx.coords.offset(preview[1])
        assertEquals(end.x - a.x, end.y - a.y, .001f)
        frame()
        down(a, shift = true)
        val target = end + Offset(-150f, 21f)
        drawings.pointerMove(info(target, shift = true), ctx, emptyList())
        drawings.pointerUp(info(target, pressed = false, shift = true), ctx, emptyList()) { _, _ -> }
        val edited = drawings.drawings.single().points
        assertEquals(preview[1], edited[1])
        assertEquals(edited[1].price, edited[0].price)
        assertTrue(edited[0].timeMs < edited[1].timeMs)
        drawings.undo()
        assertEquals(preview, drawings.drawings.single().points)
    }

    @Test fun pressingEmptyChartPassesThroughAndDeselects() {
        line(at(10, 39_000), at(30, 40_000))
        assertNotNull(drawings.selectedId)
        assertFalse(down(at(80, 41_500)), "the chart keeps its pan")
        assertNull(drawings.selectedId)
    }

    @Test fun pressesOutsideThePlotAreIgnored() {
        drawings.chooseTool(DrawingTool.TREND_LINE)
        assertFalse(down(Offset(1500f, 100f)))
        assertNull(drawings.draft)
    }

    @Test fun draggingABodyMovesTheWholeDrawingWithUndoAndRedo() {
        val a = at(10, 39_000)
        val b = at(30, 40_000)
        line(a, b)
        val before = drawings.drawings.single().points
        val grab = at(20, 39_500)
        assertTrue(down(grab))
        assertTrue(move(grab + Offset(ctx.coords.step * 5, 0f), pressed = true))
        up(grab)
        val moved = drawings.drawings.single().points
        assertEquals(before.map { ctx.coords.timeAt(ctx.coords.index(it.timeMs) + 5) }, moved.map { it.timeMs })
        drawings.undo()
        assertEquals(before, drawings.drawings.single().points)
        drawings.redo()
        assertEquals(moved, drawings.drawings.single().points)
    }

    @Test fun draggingAHandleMovesOneAnchor() {
        val a = at(10, 39_000)
        val b = at(30, 40_000)
        line(a, b)
        down(b)
        val target = at(40, 39_000)
        move(target, pressed = true)
        up(target)
        assertEquals(listOf(c(a), c(target)), drawings.drawings.single().points)
    }

    @Test fun lockedDrawingsDoNotMoveAndLetTheChartPan() {
        line(at(10, 39_000), at(30, 40_000))
        drawings.lockDrawings = true
        frame()
        assertFalse(down(at(20, 39_500)))
        assertEquals(drawings.drawings.single().id, drawings.selectedId, "still selectable")
        drawings.lockDrawings = false
        drawings.toggleLock(drawings.drawings.single().id)
        frame()
        assertFalse(down(at(20, 39_500)))
    }

    @Test fun anOrderLineUnderADrawingStaysReachable() {
        line(at(10, 39_000), at(30, 40_000))
        assertFalse(down(at(20, 39_500), lines = true))
        assertTrue(down(at(30, 40_000), lines = true), "a selected drawing's handles win")
    }

    @Test fun ctrlDragClonesAndCtrlClickDoesNot() {
        line(at(10, 39_000), at(30, 40_000))
        val grab = at(20, 39_500)
        down(grab, ctrl = true)
        up(grab)
        assertEquals(1, drawings.drawings.size)
        frame()
        down(grab, ctrl = true)
        move(grab + Offset(50f, 0f), pressed = true)
        up(grab)
        assertEquals(2, drawings.drawings.size)
    }

    @Test fun theEraserRemovesWhatItTouches() {
        line(at(10, 39_000), at(30, 40_000))
        drawings.chooseCursor(ChartCursor.ERASER)
        frame()
        assertFalse(down(at(80, 41_500)))
        assertEquals(1, drawings.drawings.size)
        assertTrue(down(at(20, 39_500)))
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun removeAllKeepsLockedDrawingsUnlessAskedNotTo() {
        line(at(10, 39_000), at(30, 40_000))
        line(at(40, 39_000), at(50, 40_000))
        drawings.toggleLock(drawings.drawings[0].id)
        drawings.removeAllDrawings()
        assertEquals(1, drawings.drawings.size)
        drawings.removeLockedToo = true
        drawings.removeAllDrawings()
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun hiddenDrawingsAreNeitherPaintedNorHit() {
        line(at(10, 39_000), at(30, 40_000))
        drawings.hideDrawings = true
        assertTrue(frame().scenes.isEmpty())
        drawings.select(null)
        assertFalse(down(at(20, 39_500)))
        drawings.hideDrawings = false
        drawings.update(drawings.drawings.single().copy(hiddenIntervals = setOf(IntervalBucket.HOURS)))
        assertTrue(frame().scenes.isEmpty())
        assertEquals(1, drawings.frame(testContext(timeframe = Timeframe.ofMinutes(5))).scenes.size, "still on the minute charts")
        assertEquals(1, drawings.frame(testContext(timeframe = Timeframe.ofSeconds(30))).scenes.size, "and on the second charts")
        drawings.update(drawings.drawings.single().copy(hiddenIntervals = setOf(IntervalBucket.SECONDS)))
        assertTrue(drawings.frame(testContext(timeframe = Timeframe.ofSeconds(30))).scenes.isEmpty())
        assertTrue(drawings.frame(testContext(timeframe = Timeframe.ofSeconds(90))).scenes.isEmpty(), "ninety seconds are a second interval")
        assertEquals(1, drawings.frame(testContext(timeframe = Timeframe.M1)).scenes.size)
        assertEquals(listOf(IntervalBucket.MINUTES, IntervalBucket.HOURS, IntervalBucket.HOURS, IntervalBucket.DAYS),
            listOf(Timeframe.ofMinutes(59), Timeframe.H1, Timeframe.ofMinutes(1439), Timeframe.D1).map(IntervalBucket::of))
    }

    @Test fun strongMagnetPlacesAnchorsOnBarValuesAndCtrlFlipsIt() {
        drawings.magnet = MagnetMode.STRONG
        drawings.chooseTool(DrawingTool.HORIZONTAL_LINE)
        val bar = ctx.coords.candles[20]
        click(at(20, bar.high + 40))
        assertEquals(bar.high.toDouble(), drawings.drawings.last().points[0].price)
        drawings.chooseTool(DrawingTool.HORIZONTAL_LINE)
        click(at(20, 41_500), ctrl = true)
        assertEquals(41_500.0, drawings.drawings.last().points[0].price)
    }

    @Test fun theZoomToolReportsTheBoxedBars() {
        drawings.toggleZoom()
        val from = at(20, 39_000)
        val to = at(40, 40_000)
        down(from)
        move(to, pressed = true)
        var range: Pair<Double, Double>? = null
        assertTrue(up(to) { a, b -> range = a to b })
        assertEquals(20.0 to 40.0, range!!.let { (a, b) -> kotlin.math.round(a) to kotlin.math.round(b) })
        assertFalse(drawings.zooming)
    }

    @Test fun theDemonstrationPenFadesAway() {
        drawings.chooseCursor(ChartCursor.DEMONSTRATION)
        val a = at(10, 39_000)
        assertTrue(down(a))
        move(a + Offset(30f, 0f), pressed = true)
        drawings.pointerUp(PointerInfo(a, false, false, false, false, 1000), ctx, emptyList()) { _, _ -> }
        assertEquals(1, drawings.demoStrokes.size)
        drawings.tickDemo(1600)
        assertTrue(drawings.demoStrokes.single().opacity in 0f..1f)
        drawings.tickDemo(9000)
        assertTrue(drawings.demoStrokes.isEmpty())
    }

    @Test fun cloneRemoveOrderAndMenu() {
        line(at(10, 39_000), at(30, 40_000))
        val first = drawings.drawings.single().id
        drawings.clone(first)
        assertEquals(2, drawings.drawings.size)
        val copy = drawings.selectedId!!
        drawings.moveOrder(copy, -1)
        assertEquals(copy, drawings.drawings.first().id)
        frame()
        assertTrue(drawings.openMenuAt(at(20, 39_500), ctx) { false })
        assertNotNull(drawings.menuAt)
        assertFalse(drawings.openMenuAt(at(90, 41_500), ctx) { false }, "not over a drawing")
        drawings.hide(first)
        assertEquals(1, frame().scenes.size)
        drawings.remove(first)
        assertEquals(1, drawings.drawings.size)
    }

    @Test fun theContextMenuDrawsAHorizontalLineInOneStepAndItCanBeUndone() {
        drawings.hideDrawings = true
        drawings.addHorizontalLine(DrawingPoint(START + 20 * HOUR, 40_125.0))
        val line = drawings.drawings.single()
        assertEquals(DrawingTool.HORIZONTAL_LINE, line.tool)
        assertEquals(listOf(DrawingPoint(START + 20 * HOUR, 40_125.0)), line.points)
        assertTrue(line.style.showPrices, "the tool's default look, with its price on the axis")
        assertEquals(line.id, drawings.selectedId)
        assertFalse(drawings.hideDrawings, "hidden drawings come back, or the new line would not show")
        assertNull(drawings.tool, "no tool is armed by it")
        assertEquals(1, ChartDrawings(store, Dispatchers.Unconfined).apply { bind("TEST") }.drawings.size, "saved like any drawing")
        drawings.undo()
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun theLayerAnchorsTheMenuLineOnTheBarUnderThePointerAtTheMenuPrice() {
        val layer = DrawingLayer(drawings).also { it.ctx = ctx }
        layer.addHorizontalLine(at(20, 39_990), 40_000)
        assertEquals(DrawingPoint(START + 20 * HOUR, 40_000.0), drawings.drawings.single().points.single(), "the tick price of the menu, not the raw pointer price")
    }

    @Test fun rightClickCancelsAPlacement() {
        drawings.chooseTool(DrawingTool.TREND_LINE)
        click(at(10, 39_000))
        assertTrue(drawings.openMenuAt(at(90, 41_500), ctx) { false })
        assertNull(drawings.draft)
        assertNull(drawings.tool)
    }

    @Test fun eachSymbolKeepsItsOwnDrawingsAndTheyComeBackAfterARestart() {
        line(at(10, 39_000), at(30, 40_000))
        drawings.bind("OTHER")
        assertTrue(drawings.drawings.isEmpty())
        assertNull(drawings.selectedId)
        line(at(40, 39_000), at(50, 40_000), DrawingTool.RECTANGLE)
        drawings.magnet = MagnetMode.WEAK
        drawings.toggleFavorite(DrawingTool.FIB_RETRACEMENT)
        val reopened = ChartDrawings(store, Dispatchers.Unconfined)
        reopened.bind("TEST")
        assertEquals(DrawingTool.TREND_LINE, reopened.drawings.single().tool)
        reopened.bind("OTHER")
        assertEquals(DrawingTool.RECTANGLE, reopened.drawings.single().tool)
        assertEquals(MagnetMode.WEAK, reopened.magnet)
        assertEquals(listOf(DrawingTool.FIB_RETRACEMENT), reopened.favorites)
    }

    /** Two chart windows: one library, a controller each. */
    @Test fun chartsOfOneLibraryShareASymbolsDrawingsAndKeepTheirOwnToolAndSelection() {
        val library = DrawingLibrary(store, Dispatchers.Unconfined)
        val first = ChartDrawings(library).apply { bind("TEST") }
        val second = ChartDrawings(library).apply { bind("TEST") }
        first.addHorizontalLine(DrawingPoint(START + 20 * HOUR, 40_125.0))
        val line = first.drawings.single()
        assertEquals(listOf(line), second.drawings, "the other chart of the symbol shows it at once")
        assertEquals(line.id, first.selectedId)
        assertNull(second.selectedId, "a selection belongs to the chart it was made in")
        second.chooseTool(DrawingTool.RECTANGLE)
        assertNull(first.tool, "so does the armed tool")
        second.cancelTool()

        // A chart of another symbol has that symbol's list.
        second.bind("OTHER")
        assertTrue(second.drawings.isEmpty())
        second.addHorizontalLine(DrawingPoint(START + 5 * HOUR, 39_500.0))
        assertEquals(listOf(line), first.drawings)
        second.bind("TEST")
        assertEquals(listOf(line), second.drawings)

        // A drawing removed in one chart is gone from the other, whose selection of it ends without a trace.
        second.remove(line.id)
        assertTrue(first.drawings.isEmpty())
        assertNull(first.selected)
        assertEquals(setOf("OTHER"), ChartDrawings(store, Dispatchers.Unconfined).let { reopened -> listOf("TEST", "OTHER").filter { reopened.bind(it); reopened.drawings.isNotEmpty() }.toSet() },
            "what is saved is the library, whichever chart changed it")
    }

    /** A symbol's history is one, so undoing in a chart never drops what another chart of the symbol drew since. */
    @Test fun chartsOfOneSymbolShareItsUndoHistory() {
        val library = DrawingLibrary(store, Dispatchers.Unconfined)
        val first = ChartDrawings(library).apply { bind("TEST") }
        val second = ChartDrawings(library).apply { bind("TEST") }
        val other = ChartDrawings(library).apply { bind("OTHER") }
        first.addHorizontalLine(DrawingPoint(START + 20 * HOUR, 40_125.0))
        second.addHorizontalLine(DrawingPoint(START + 30 * HOUR, 40_500.0))
        val (one, two) = first.drawings
        assertTrue(first.canUndo && second.canUndo)
        assertFalse(other.canUndo, "another symbol's history is its own")
        first.undo()
        assertEquals(listOf(one), second.drawings, "the last step on the symbol goes, not the first chart's own older one")
        assertNull(second.selected, "the chart that had drawn it no longer has it selected")
        assertTrue(second.canRedo)
        second.redo()
        assertEquals(listOf(one, two), first.drawings)
        first.undo(); second.undo()
        assertTrue(first.drawings.isEmpty())
        assertFalse(first.canUndo || second.canUndo)

        // The history of a symbol waits for the chart that comes back to it.
        first.redo()
        first.bind("OTHER")
        assertFalse(first.canUndo)
        first.bind("TEST")
        assertTrue(first.canUndo)
        first.undo()
        assertTrue(second.drawings.isEmpty())
    }

    /** A Fibonacci set up once is drawn that way again: the default keeps its levels, look, settings and intervals. */
    @Test fun aToolsSavedDefaultKeepsEverySettingAndNewDrawingsStartWithIt() {
        line(at(10, 39_000), at(30, 40_000), DrawingTool.FIB_RETRACEMENT)
        val fib = drawings.drawings.single()
        val levels = fib.levels.map { if (it.value == .5) it.copy(value = .55, color = "#FF0000") else it } + DrawingLevel(2.618, "#00FF00")
        val custom = fib.copy(style = fib.style.copy(color = "#123456", reverse = true, showPrices = false), levels = levels,
            hiddenIntervals = setOf(IntervalBucket.SECONDS), text = "own text")
        assertFalse(drawings.hasDefault(DrawingTool.FIB_RETRACEMENT))
        drawings.setAsDefault(custom)
        assertTrue(drawings.hasDefault(DrawingTool.FIB_RETRACEMENT))
        line(at(40, 39_000), at(50, 40_000), DrawingTool.FIB_RETRACEMENT)
        val next = drawings.drawings.last()
        assertEquals(Triple(custom.style, levels, setOf(IntervalBucket.SECONDS)), Triple(next.style, next.levels, next.hiddenIntervals))
        assertEquals("", next.text, "content is the drawing's own")
        assertNotEquals(custom.points, next.points)
        assertEquals(fib.style, drawings.drawings.first().style, "drawings made before keep their settings")

        // Settings kept as params go with it; a param that places one drawing does not.
        line(at(10, 39_000), at(30, 40_000), DrawingTool.REGRESSION_TREND)
        drawings.setAsDefault(drawings.drawings.last().let { it.copy(params = it.params + ("upper" to 3.5)) })
        line(at(40, 39_000), at(60, 40_000), DrawingTool.REGRESSION_TREND)
        assertEquals(3.5, drawings.drawings.last().param("upper"))
        val table = newDrawing(DrawingTool.TABLE, "t", listOf(DrawingPoint(START, 40_000.0)))
        assertEquals(emptyMap(), DrawingDefaults.of(table.copy(params = table.params + ("screenX" to .9))).params)

        // The built-in settings come back, for the tool and in the dialog, the drawing's own content kept.
        val factory = drawings.builtInSettings(custom)
        assertEquals(Triple(fib.style, fib.levels, emptySet<IntervalBucket>()), Triple(factory.style, factory.levels, factory.hiddenIntervals))
        assertEquals(Triple(custom.id, custom.points, "own text"), Triple(factory.id, factory.points, factory.text))
        drawings.clearDefault(DrawingTool.FIB_RETRACEMENT)
        assertFalse(drawings.hasDefault(DrawingTool.FIB_RETRACEMENT))
        line(at(70, 39_000), at(80, 40_000), DrawingTool.FIB_RETRACEMENT)
        assertEquals(fib.levels, drawings.drawings.last().levels)
    }

    @Test fun splitPanesShareToolDefaultsWithoutSharingDrawings() {
        val global = DrawingLibrary(store, Dispatchers.Unconfined)
        val paneStore = MemorySnapshotStore()
        val main = ChartDrawings(global).apply { bind("TEST") }
        val pane = ChartDrawings(DrawingLibrary(paneStore, Dispatchers.Unconfined), global).apply { bind("TEST") }
        val point = DrawingPoint(START, 39_000.0)
        main.addHorizontalLine(point)
        val styled = main.drawings.single().copy(style = main.drawings.single().style.copy(color = "#123456", width = 3f))
        main.setAsDefault(styled)
        assertTrue(pane.hasDefault(DrawingTool.HORIZONTAL_LINE))
        pane.addHorizontalLine(point)
        assertEquals("#123456", pane.drawings.single().style.color)
        assertEquals(1, main.drawings.size, "drawings remain local to each pane")
        pane.setAsDefault(pane.drawings.single().copy(style = pane.drawings.single().style.copy(color = "#ABCDEF")))
        main.addHorizontalLine(point)
        assertEquals("#ABCDEF", main.drawings.last().style.color)
        val restarted = DrawingLibrary(store, Dispatchers.Unconfined)
        val another = ChartDrawings(DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined), restarted).apply { bind("OTHER") }
        another.addHorizontalLine(point)
        assertEquals("#ABCDEF", another.drawings.single().style.color)
        pane.clearDefault(DrawingTool.HORIZONTAL_LINE)
        assertFalse(main.hasDefault(DrawingTool.HORIZONTAL_LINE))
    }

    @Test fun savedDefaultsComeBackAfterARestartAndOldStyleOnlyDefaultsStillApply() {
        drawings.addHorizontalLine(DrawingPoint(START + 20 * HOUR, 40_125.0))
        val line = drawings.drawings.single()
        drawings.setAsDefault(line.copy(style = line.style.copy(color = "#ABCDEF", width = 3f), hiddenIntervals = setOf(IntervalBucket.DAYS)))
        val reopened = ChartDrawings(store, Dispatchers.Unconfined).apply { bind("OTHER") }
        assertTrue(reopened.hasDefault(DrawingTool.HORIZONTAL_LINE))
        reopened.addHorizontalLine(DrawingPoint(START, 39_000.0))
        val restored = reopened.drawings.single()
        assertEquals(Triple("#ABCDEF", 3f, setOf(IntervalBucket.DAYS)), Triple(restored.style.color, restored.style.width, restored.hiddenIntervals))

        // A file saved before whole defaults existed holds a look per tool; it still applies until a new default replaces it.
        val legacy = MemorySnapshotStore().apply {
            write("chart-drawing-tools-v1", kotlinx.serialization.json.Json.encodeToString(DrawingToolPrefs(defaults = mapOf(DrawingTool.HORIZONTAL_LINE to DrawingStyle("#FEDCBA")))))
        }
        val old = ChartDrawings(legacy, Dispatchers.Unconfined).apply { bind("TEST") }
        assertTrue(old.hasDefault(DrawingTool.HORIZONTAL_LINE))
        old.addHorizontalLine(DrawingPoint(START, 39_000.0))
        assertEquals("#FEDCBA", old.drawings.single().style.color)
        old.clearDefault(DrawingTool.HORIZONTAL_LINE)
        assertFalse(old.hasDefault(DrawingTool.HORIZONTAL_LINE))
    }

    @Test fun anUnreadableFileIsSetAsideNotOverwritten() {
        store.write("chart-drawings-v1", "{broken")
        val reopened = ChartDrawings(store, Dispatchers.Unconfined)
        assertNotNull(reopened.notice)
        assertEquals("{broken", store.read("chart-drawings-v1-unreadable"))
        assertEquals("{broken", store.read("chart-drawings-v1"), "left alone until something is saved")
    }

    @Test fun defaultsApplyToNewDrawings() {
        line(at(10, 39_000), at(30, 40_000))
        val styled = drawings.drawings.single().let { it.copy(style = it.style.copy(color = "#FF0000", width = 4f)) }
        drawings.setAsDefault(styled)
        line(at(40, 39_000), at(50, 40_000))
        assertEquals("#FF0000", drawings.drawings.last().style.color)
    }

    @Test fun toolChoiceRemembersTheGroupAndTogglesOff() {
        assertEquals(DrawingTool.TREND_LINE, drawings.recentTool(ToolGroup.TREND))
        drawings.chooseTool(DrawingTool.PITCHFORK)
        assertEquals(DrawingTool.PITCHFORK, drawings.recentTool(ToolGroup.TREND))
        drawings.chooseTool(DrawingTool.PITCHFORK)
        assertNull(drawings.tool, "choosing the armed tool again disarms it")
    }

    @Test fun everyToolIsInTheToolbarOnce() {
        val listed = ToolGroup.entries.flatMap { it.tools } + DrawingTool.ICON + DrawingTool.MEASURE
        assertEquals(DrawingTool.entries.toSet(), listed.toSet())
        assertEquals(listed.size, listed.toSet().size)
    }
}
