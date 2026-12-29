package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.drawing.*
import com.unitrading.cloud.MobileLayoutStore
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CaptionTemplatesUiTest {
    @Test fun newLibraryStaysPrivateAndDetectsCompetingChanges() = runBlocking {
        val disk = MemorySnapshotStore()
        val originalLayout = MobileLayoutStore(disk).capture(3)
        val first = CaptionLibrary(disk)
        val second = CaptionLibrary(disk)
        first.load()
        second.load()
        val initial = assertNotNull(first.local)
        val preset = CaptionTemplate("My line", "{{symbol}} {{price}}", "#ffaa00", 6, 24, favorite = true)
        val next = initial.copy(book = initial.book.put(null, preset).move(8, 0), mode = CaptionMode.CONTENT)
        first.save(initial, next)
        assertEquals(409, assertFailsWith<TemplateFailure> { second.save(initial, initial) }.status)
        second.load()
        assertEquals(next, second.local)
        assertEquals(originalLayout, MobileLayoutStore(disk).capture(3))
        assertFails { next.book.put(null, preset.copy(name = preset.name.uppercase())) }
        assertFails { next.book.put(0, preset.copy(slot = 9)) }
        assertFails { next.book.put(0, preset.copy(text = "")) }
        assertFails { next.book.put(0, preset.copy(color = "invalid")) }
        val key = disk.keys().single { it.startsWith("drawing-text-presets") }
        disk.write(key, "{")
        assertFails { first.save(next, initial) }
        assertEquals("{", disk.read(key))
    }

    private fun DesktopComposeUiTest.ready(tag: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
    }

    @Test fun createEditPinMoveApplyAndDeleteWithoutLosingOriginalLine() =
        runDesktopComposeUiTest(width = 920, height = 730) {
            val disk = MemorySnapshotStore()
            val drawings = ChartDrawings(disk)
            drawings.bind("MES")
            drawings.addHorizontalLine(DrawingPoint(1234567, 540000.0))
            val original = assertNotNull(drawings.selected)
            val library = drawings.templates.captions
            setContent { TradingTheme { Box(Modifier.fillMaxSize()) { DrawingFloatingBar(drawings) } } }
            fun click(tag: String) {
                ready(tag)
                onNodeWithTag(tag).performScrollTo().performClick()
                waitForIdle()
            }
            ready("bar-captions-false-0")
            onNodeWithTag("bar-captions").performClick()
            ready("caption-new")
            onNodeWithTag("caption-new").performClick()
            onNodeWithTag("caption-name").performTextReplacement("Session")
            click("caption-body-insert-symbol")
            click("caption-body-insert-price")
            click("caption-favorite")
            click("caption-slot-7")
            click("caption-width-4")
            onNodeWithTag("caption-save").performClick()
            click("caption-up-8")
            click("caption-edit-7")
            onNodeWithTag("caption-name").performTextReplacement("Renamed")
            onNodeWithTag("caption-save").performClick()
            ready("caption-mode-CONTENT")
            onNodeWithTag("caption-mode-CONTENT").performClick()
            ready("caption-close")
            onNodeWithTag("caption-close").performClick()
            click("bar-captions-false-7")
            runOnIdle {
                assertEquals(original.copy(text = "{{symbol}}{{price}}"), drawings.selected)
                assertEquals("Renamed", library.local!!.book.items[7].name)
                assertEquals(7, library.local!!.book.items[7].slot)
                assertEquals(4f, library.local!!.book.items[7].width)
            }
            onNodeWithTag("bar-captions").performClick()
            click("caption-delete-7")
            onNodeWithTag("caption-confirm-delete").performClick()
            ready("caption-close")
            onNodeWithTag("caption-close").performClick()
            onNodeWithTag("bar-captions-false-7").assertDoesNotExist()
            assertEquals(8, library.local!!.book.items.size)
        }
}
