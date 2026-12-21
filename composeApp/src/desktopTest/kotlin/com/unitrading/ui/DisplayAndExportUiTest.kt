package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.toAwtImage
import javax.imageio.ImageIO
import java.io.File
import com.unitrading.app.*
import com.unitrading.chart.*
import kotlinx.coroutines.*
import java.awt.EventQueue
import java.awt.Toolkit
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DisplayAndExportUiTest {
    @Test fun chooserRunsAfterDispatchAndCancelledWorkCannotOpenIt() {
        var opened = false
        var stale = false
        EventQueue.invokeAndWait {
            val scope = CoroutineScope(Dispatchers.Unconfined)
            scope.launch { awaitLogDestination("mock") { opened = true; null } }
            scope.launch { awaitLogDestination("late") { stale = true; null } }.cancel()
            assertFalse(opened)
        }
        EventQueue.invokeAndWait {}
        assertTrue(opened)
        assertFalse(stale)
    }

    @Test fun realExportRowCancelThenSaveAndRecoverAfterFileExists() = runDesktopComposeUiTest(width = 640,height = 180) {
        val dir = Files.createTempDirectory("mockExport").toFile()
        val file = dir.resolve("report.zip")
        var opened = 0
        try {
            setContent {
                DesktopApiExportRow {
                    check(EventQueue.isDispatchThread())
                    val loop = Toolkit.getDefaultToolkit().systemEventQueue.createSecondaryLoop()
                    EventQueue.invokeLater { loop.exit() }
                    check(loop.enter())
                    if (++opened == 1) null else file
                }
            }
            fun clickAndWait(n:Int) {
                val row = onNodeWithTag("settings-export-api-log")
                row.performMouseInput { click(center) }
                waitUntil(timeoutMillis=5000) { opened == n && isEnabled().matches(row.fetchSemanticsNode()) }
            }
            val row = onNodeWithTag("settings-export-api-log")
            val click = row.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            runOnIdle { repeat(20) { click() } }
            waitUntil(timeoutMillis=5000) { opened == 1 && isEnabled().matches(row.fetchSemanticsNode()) }
            waitForIdle()
            assertEquals(1,opened)
            assertFalse(file.exists())
            clickAndWait(2)
            ZipFile(file).use { assertTrue(it.size() >= 3) }
            val original = file.readBytes()
            clickAndWait(3)
            assertContentEquals(original,file.readBytes())
            onNodeWithText("文件已存在，请换一个文件名").assertExists()
        } finally { dir.deleteRecursively() }
    }

    @Test fun changesFromSecondTabDoNotEditMain() = runDesktopComposeUiTest(width=1500,height=870) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(),listOf(broker),includeDemoBrokers=false).apply { paused.value=true }
        val windows = FakePanelWindows()
        setContent {
            CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP, LocalPanelWindowHost provides windows) {
                TradingScreen(runtime)
            }
        }
        onNodeWithTag("chart-new-workspace").performClick()
        waitUntil(timeoutMillis=5000) { runtime.desktopLayoutTarget?.invoke() == "c1" }
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        onNodeWithTag("settings-chart-watermark").performScrollTo().assertIsOn().performClick()
        val store = runtime.chartPreferences.preferences
        waitUntil(timeoutMillis=5000) { !store.value.displayFor("c1").showChartWatermark }
        assertTrue(store.value.showChartWatermark)
        onNodeWithTag("settings-candle-colors").performScrollTo().performClick()
        onNodeWithTag("theme-color-UP").performTextReplacement("#2165C5")
        waitForIdle()
        System.getProperty("unitrading.capture.display")?.let { file ->
            ImageIO.write(onNodeWithTag("theme-settings").captureToImage().toAwtImage(),"png",File(file))
        }
        onNodeWithTag("theme-save").performClick()
        waitUntil(timeoutMillis=5000) { store.value.displayFor("c1").candleColors["UP"] == "#2165C5" }
        assertTrue(store.value.candleColors.isEmpty())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun fullChartUsesObjectTreeLayerOrder() = runDesktopComposeUiTest(width=1520,height=880) {
        val broker = OfflineOrderBroker()
        val files = MemorySnapshotStore()
        val runtime = TradingRuntime(files,listOf(broker),includeDemoBrokers=false).apply { paused.value=true }
        val configs = listOf(IndicatorConfig("fast",IndicatorKind.MA),IndicatorConfig("slow",IndicatorKind.MA))
        runBlocking { assertTrue(runtime.indicators.update { configs }) }
        setContent { CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) } }
        val layers = runtime.objectLayersForChart("main")
        fun move(action:String, check:(Long)->Boolean) {
            onNodeWithTag("indicator-row-fast").performMouseInput { moveTo(center) }
            onNodeWithTag("indicator-layer-menu-fast").performClick()
            onNodeWithTag("indicator-layer-$action-fast").performClick()
            waitUntil(timeoutMillis=5000) { check(layers.forSymbol(broker.spec.symbol)[indicatorLayerKey("fast")] ?: 0L) }
        }
        move("front") { it == 2L }
        move("backward") { it == 1L }
        move("back") { it < 0L }
        move("forward") { it == 1L }
        assertEquals(configs,runtime.indicators.settings.value.indicators)
        assertTrue(layers.forSymbol("other").isEmpty())
        assertTrue(broker.placed.isEmpty())
    }
}
