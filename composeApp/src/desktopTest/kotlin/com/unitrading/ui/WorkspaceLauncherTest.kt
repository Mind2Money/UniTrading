package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.toAwtImage
import com.unitrading.app.*
import com.unitrading.chart.PriceAxisSettings
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import java.io.File
import javax.imageio.ImageIO

@OptIn(ExperimentalTestApi::class)
class WorkspaceLauncherTest {
    private val source = listOf("指数日内","黄金趋势","原油观察","外汇","短线").mapIndexed { i, name ->
        LayoutEntry(name,"revision$i",i==0,1)
    }

    @Test fun desktopCollapsesCloudOnly() = overflow(6, 5, true)
    @Test fun desktopCollapsesLocalOnly() = overflow(4, 6, true)
    @Test fun desktopCollapsesBothIndependently() = overflow(7, 6, true)
    @Test fun tabletStillListsEverything() = overflow(6, 6, false)

    private fun overflow(cloudCount: Int, localCount: Int, desktop: Boolean) =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val cloud = CommunityActions({}, {})
            val entries = List(cloudCount) { LayoutEntry("Cloud $it", "$it", it == cloudCount - 1, 1) }
            val templates = List(localCount) { ChartTemplate("Local $it", emptyList(), PriceAxisSettings()) }
            val selections = mutableListOf<String>()
            cloud.catalog = LayoutCatalog({ entries }, { _, _, _ -> error("unexpected fetch") }, {}, { _, _ -> }, { _, _ -> })
            val launcher = WorkspaceLauncher(cloud, {}, {}, { selections.add(it.title) }, { templates },
                { selections.add(it.name) }, { true })
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides if (desktop) ChartPlatform.DESKTOP else ChartPlatform.ANDROID) {
                    TradingTheme { WorkspaceAddButton(androidx.compose.ui.Modifier.testTag("open"), true, launcher) {} }
                }
            }
            fun tap(tag: String) { onNodeWithTag(tag).performScrollTo().performClick(); waitForIdle() }
            fun open() {
                onNodeWithTag("open").performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithTag(if (desktop && cloudCount > 5) "workspace-all" else "workspace-template-0")
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }
            open()
            if (desktop && cloudCount > 5) {
                onNodeWithTag("workspace-template-0").assertDoesNotExist()
                tap("workspace-all")
            } else onNodeWithTag("workspace-all").assertDoesNotExist()
            onNodeWithTag("workspace-template-${cloudCount - 1}").assertExists()
            tap("workspace-template-0")
            open()
            if (desktop && localCount > 5) {
                onNodeWithTag("workspace-local-0").assertDoesNotExist()
                tap("workspace-all-local")
            } else onNodeWithTag("workspace-all-local").assertDoesNotExist()
            tap("workspace-local-${localCount - 1}")
            runOnIdle { assertEquals(listOf("Cloud ${cloudCount - 1}", "Local 0"), selections) }
        }

    @Test fun sameNameSwitchesAndLocalTemplateNeverReplacesCloudTab() =
        runDesktopComposeUiTest(width = 1680, height = 920) {
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(OfflineOrderBroker()),includeDemoBrokers = false)
                .apply { paused.value = true }
            val cloud = CommunityActions({}, {})
            var gets = 0
            var lists = 0
            cloud.names = mapOf("main" to "指数日内")
            cloud.catalog = LayoutCatalog({
                lists++
                source
            }, { _,_,_ -> gets++; error("not expected") },
                { id -> cloud.names -= id },
                { _,to -> cloud.names -= to },
                { id,name -> cloud.names += id to "模板 · $name" })
            runBlocking {
                for (key in listOf("波段观察","指数日内","均线组合")) {
                    assertTrue(runtime.chartTemplates.save(ChartTemplate(key, emptyList(), PriceAxisSettings(inverted = true))))
                }
            }
            val panels = FakePanelWindows()
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP, LocalCommunity provides cloud,
                    LocalPanelWindowHost provides panels) { TradingScreen(runtime) }
            }
            fun tap(tag:String) { onNodeWithTag(tag).performScrollTo().performClick(); waitForIdle() }
            fun menu() {
                tap("chart-new-workspace")
                waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("workspace-template-0").fetchSemanticsNodes().isNotEmpty() }
            }
            fun loaded(id:String) {
                waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("workspace-tab-$id").fetchSemanticsNodes().isNotEmpty() }
                waitForIdle()
            }
            menu()
            onNodeWithTag("workspace-tab-c1").assertDoesNotExist()
            onNodeWithTag("workspace-copy").assertIsDisplayed()
            onNodeWithTag("workspace-local-0").assertIsDisplayed()
            System.getProperty("unitrading.capture.launcher")?.let { file ->
                ImageIO.write(onNodeWithTag("workspace-new-menu").captureToImage().toAwtImage(),"png",File(file))
            }
            onNodeWithTag("workspace-all").assertDoesNotExist()
            onNodeWithTag("workspace-template-4").assertExists()
            onNodeWithTag("workspace-back").assertDoesNotExist()
            onNodeWithTag("workspace-all-local").assertDoesNotExist()
            onNodeWithTag("workspace-local-2").performScrollTo().assertIsDisplayed()
            tap("workspace-local-1")
            loaded("c1")
            onNodeWithTag("workspace-layout-c1",useUnmergedTree=true).assertDoesNotExist()
            onNodeWithTag("workspace-layout-main",useUnmergedTree=true).assertDoesNotExist()
            assertEquals("指数日内",cloud.names["main"])
            assertEquals(true,runtime.chartPreferences.preferences.value.workspaceAxes["c1"]?.inverted)
            assertFalse(runtime.chartPreferences.priceAxis.value.inverted)
            menu()
            tap("workspace-template-0")
            waitUntil(timeoutMillis = 5000) { runtime.desktopLayoutTarget?.invoke()=="main" }
            assertEquals(0,gets)
            onNodeWithTag("workspace-tab-c2").assertDoesNotExist()
            menu()
            tap("workspace-copy")
            loaded("c2")
            assertNull(cloud.names["c2"])
            assertEquals("指数日内",cloud.names["main"])
            onNodeWithTag("workspace-layout-c2",useUnmergedTree=true).assertDoesNotExist()
            menu()
            tap("workspace-blank")
            loaded("c3")
            assertNull(cloud.names["c3"])
            assertTrue(runtime.indicatorsForChart("c3").settings.value.indicators.isEmpty())
            assertEquals(4,lists)
            runOnIdle { assertTrue(cloud.focusTab?.invoke("main") == true) }
            waitUntil(timeoutMillis = 5000) { runtime.desktopLayoutTarget?.invoke() == "main" }
            waitForIdle()
            assertEquals(0,gets)
            System.getProperty("unitrading.capture.launcher")?.let { file ->
                ImageIO.write(onNodeWithTag("chart-workspace-tabs").captureToImage().toAwtImage(),
                    "png",File(File(file).parentFile,"UniTrading-TabStrip.png"))
            }
        }
}
