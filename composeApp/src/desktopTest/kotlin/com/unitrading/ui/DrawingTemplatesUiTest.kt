package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.PriceAxisMenu
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.drawing.*
import com.unitrading.cloud.MobileLayoutStore
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DrawingTemplatesUiTest {
    // Templates read from Dispatchers.Default. Advancing only virtual frames
    // can starve that real worker when the full UI suite runs concurrently.
    private fun DesktopComposeUiTest.awaitReady(tag: String) {
        val until = System.nanoTime() + 5_000_000_000L
        do {
            Thread.sleep(20)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            if (onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()) return
        } while (System.nanoTime() < until)
        onNodeWithTag(tag).assertIsEnabled()
    }

    private val tool = DrawingTool.TREND_LINE
    private val src = Drawing("first",tool,listOf(DrawingPoint(1L,23.0),DrawingPoint(2L,36.0)),
        DrawingStyle("#ee4455",3f),text="One")
    private val template = DrawingDefaults.of(src)

    @Test fun persistsAcrossReopenWithoutChangingDefaultsOrCloudArchive() = runBlocking {
        val store = MemorySnapshotStore()
        val drawings = ChartDrawings(store)
        drawings.setAsDefault(src)
        assertTrue(drawings.flush())
        val before = MobileLayoutStore(store).capture(3)
        val saved = drawings.templates
        saved.edit(tool,"红",null,template)
        val green = template.copy(style=DrawingStyle("#119922"))
        saved.edit(tool,"绿",null,green)
        assertEquals(before,MobileLayoutStore(store).capture(3))
        val next = ChartDrawings(store)
        assertTrue(next.hasDefault(tool))
        assertEquals(2,next.templates.list(tool).size)
        assertTrue(next.templates.list(DrawingTool.RAY).isEmpty())
        val other = src.copy(id="second",points=listOf(DrawingPoint(3L,40.0)),text="Two")
        val applied = next.templates.list(tool).getValue("绿").applyTo(other)
        assertEquals(other.copy(style=green.style),applied)
        assertFails { saved.edit(tool,"红",null,green) }
        assertFails { saved.edit(tool,"   ",null,green) }
        saved.edit(tool,"红",template,green)
        assertFails { next.templates.edit(tool,"红",template,null) }
        next.clearDefault(tool)
        assertEquals(2,next.templates.list(tool).size)
        assertEquals(mapOf("绿" to green),next.templates.edit(tool,"红",green,null))
    }

    @Test fun unreadableLibraryIsNeverOverwritten() = runBlocking {
        val disk = MemorySnapshotStore()
        val presets = DrawingTemplates(disk)
        presets.edit(tool,"A",null,template)
        val key = disk.keys().single()
        disk.write(key,"broken")
        assertFails { presets.edit(tool,"B",null,template) }
        assertEquals("broken",disk.read(key))
    }

    @Test fun phoneAndDesktopCanSavePreviewAndDelete() {
        for (width in listOf(360,900)) runDesktopComposeUiTest(width=width,height=720) {
            val presets = DrawingTemplates(MemorySnapshotStore())
            var applied: DrawingDefaults? = null
            setContent { TradingTheme { DrawingTemplateDialog(presets,src,true,false,{}) { _, value -> applied=value } } }
            waitForIdle()
            awaitReady("template-name")
            onNodeWithTag("template-name").performTextInput("A")
            onNodeWithTag("template-save").performClick()
            awaitReady("template-apply-0")
            onNodeWithTag("template-apply-0").performClick()
            runOnIdle { assertEquals(template,applied) }
            onNodeWithTag("template-name").performTextInput("A")
            onNodeWithTag("template-save").performClick()
            onNodeWithTag("template-cancel").performClick()
            onNodeWithTag("template-delete-0").performClick()
            onNodeWithTag("template-confirm").performClick()
            awaitReady("template-name")
            onNodeWithTag("template-apply-0").assertDoesNotExist()
            assertTrue(runBlocking { presets.list(tool).isEmpty() })
        }
    }

    @Test fun onlyDesktopPriceMenuIsNinetyPercent() {
        for (platform in listOf(ChartPlatform.DESKTOP,ChartPlatform.ANDROID)) {
            runDesktopComposeUiTest(width=920,height=800) {
                setContent { TradingTheme {
                    CompositionLocalProvider(LocalChartPlatform provides platform, LocalDensity provides Density(1f)) {
                        PriceAxisMenu(true,0,PriceAxisSettings(),true,true,{},{},{},{},{})
                    }
                } }
                val width=onNodeWithTag("price-axis-menu").fetchSemanticsNode().size.width
                assertEquals(if(platform==ChartPlatform.DESKTOP) 252 else 280,width)
            }
        }
    }

    @Test fun templatePreviewCanBeCancelledInDrawingSettings() = runDesktopComposeUiTest(width = 940,height = 810) {
        val drawings = ChartDrawings(MemorySnapshotStore())
        val instrument = OfflineOrderBroker().spec
        drawings.bind(instrument.symbol)
        drawings.addHorizontalLine(DrawingPoint(1L,5500.0))
        val line = drawings.drawings.single()
        val alternate = DrawingDefaults.of(line.copy(style = line.style.copy(color = "#FF8800")))
        runBlocking { drawings.templates.edit(line.tool,"Orange",null,alternate) }
        drawings.openSettings(line.id)
        setContent { TradingTheme { DrawingSettingsDialog(drawings,instrument) } }
        onNodeWithTag("drawing-templates").performClick()
        awaitReady("template-quick-false-0")
        onNodeWithTag("template-quick-false-0").performClick()
        runOnIdle { assertEquals("#FF8800",drawings.drawings.single().style.color) }
        onNodeWithTag("drawing-settings-cancel").performClick()
        runOnIdle { assertEquals(line,drawings.drawings.single()) }
    }
}
