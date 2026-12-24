package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.cloud.*
import com.unitrading.desktopCommunityEnabled
import kotlin.test.*
import kotlinx.serialization.json.Json

@OptIn(ExperimentalTestApi::class)
class LayoutUpdateTest {
    @Test fun onlyLayoutContentMarksThisTab() {
        val disk = MemorySnapshotStore()
        val device = DeviceLayouts(disk)
        val marks = LayoutMarks(disk)
        val base = ChartPreferences(lastSymbols = mapOf("feed" to "MNQ"),
            extraCharts = listOf(SavedChart("c1", mapOf("feed" to "ES"), 60)), workspaceOrder = listOf("main", "c1"))
        fun prefs(p: ChartPreferences) = disk.write("chart-v1", Json.encodeToString(p))
        fun dirty() = marks.dirty("main", "")
        prefs(base)
        device.save("main", "test", false, false)
        device.bind("main","test")
        assertFalse(dirty())
        prefs(base.copy(lastTimeframeSeconds = 300, selectedWorkspace = "c1",
            extraCharts = listOf(SavedChart("c1",mapOf("feed" to "CL"),600))))
        disk.write("chart-views-v1","{}")
        disk.write("chart-drawing-tools-v1","{}")
        assertFalse(dirty())
        prefs(base.copy(lastSymbols = mapOf("feed" to "CL")))
        assertTrue(dirty())
        prefs(base.copy(candleColors = mapOf("UP" to "#00ff00")))
        assertTrue(dirty())
        prefs(base)
        val indicators = """{"indicators":[{"id":"i","kind":"SMA","visible":true}]}"""
        disk.write("indicators-v1",indicators)
        assertTrue(dirty())
        val drawing = """{"MNQ":[{"id":"d","points":[{"timeMs":100,"price":5.0}],"locked":false}]}"""
        disk.write("chart-drawings-v1",drawing)
        device.save("main","test",false,true)
        assertFalse(dirty())
        disk.write("indicators-v1",indicators.replace("true","false"))
        disk.write("chart-drawings-v1",drawing.replace("false","true"))
        assertFalse(dirty())
        disk.write("chart-drawings-v1",drawing.replace("5.0","6.0"))
        assertTrue(dirty())
        disk.write("chart-drawings-v1","{}")
        assertTrue(dirty())
        disk.write("chart-drawings-v1",drawing)
        assertFalse(dirty())
        disk.write("indicators-v1","{}")
        assertTrue(dirty())
        val rev = "a".repeat(24)
        LocalLayoutLinks(disk).save("owner",mapOf("main" to LocalLink("cloud",rev)))
        marks.saved(rev,CloudArchive(0,captureLayouts(disk,0)))
        assertFalse(marks.dirty("main","owner"))
        prefs(base.copy(lastTimeframeSeconds = 180))
        assertFalse(marks.dirty("main","owner"))
        disk.write("indicators-v1",indicators)
        assertTrue(marks.dirty("main","owner"))
        assertFalse(dirty())
    }

    @Test fun normalMacLaunchEnablesCommunity() {
        assertTrue(desktopCommunityEnabled(false,"Mac OS X"))
        assertTrue(desktopCommunityEnabled(false,"Windows 11"))
        assertFalse(desktopCommunityEnabled(true,"Mac OS X"))
    }

    @Test fun focusedChartSavesWithoutMenu() = runDesktopComposeUiTest(width=1440,height=960) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(),listOf(broker)).apply { paused.value = true }
        val tabs = mutableListOf<String>()
        val actions = CommunityActions({},{}).apply { saveLayout = { tabs.add(it) } }
        setContent {
            CompositionLocalProvider(LocalCommunity provides actions, LocalDensity provides Density(1f),
                LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
        }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
        val chart = onNodeWithTag("trading-chart")
        chart.performMouseInput { click(center) }
        chart.performKeyInput {
            keyDown(Key.CtrlLeft)
            keyDown(Key.S)
            keyUp(Key.CtrlLeft)
            keyUp(Key.S)
            keyDown(Key.MetaLeft)
            pressKey(Key.S)
            keyUp(Key.MetaLeft)
        }
        runOnIdle { assertEquals(listOf("main","main"),tabs) }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun authorsAndLegacyResponses() = runDesktopComposeUiTest(width=400,height=500) {
        val api = CommunityPine({1L}) { _,op,body ->
            check(op == "pine-index" && body.decodeToString().contains("\"authors\":true"))
            """{"items":[{"id":2,"title":"NW Gauss","mine":true,"access":"open","author":"Alice"},{"id":1,"title":"EMA","mine":false,"access":"open"}],"more":false}""".encodeToByteArray()
        }
        setContent { TradingTheme { CommunityPinePanel(api,emptyList(),"","",true,true,{},add = {}) } }
        waitUntil(timeoutMillis = 10000) { onAllNodesWithTag("pine-entry-2").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("pine-author-2",useUnmergedTree=true).assertTextContains("Alice")
        onNodeWithTag("pine-entry-1").assertIsDisplayed()
    }
}
