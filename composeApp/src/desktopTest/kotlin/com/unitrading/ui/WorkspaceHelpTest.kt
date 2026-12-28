package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToImageBitmap
import unitrading.composeapp.generated.resources.Res
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class WorkspaceHelpTest {
    @Test fun allChaptersAndSearchDestinations() = runBlocking {
        val guide = readHelpManual()
        assertEquals((0..16).map { it.toString().padStart(2, '0') }, guide.chapters.map { it.id })
        assertEquals(169, guide.topics.size)
        assertTrue(guide.search("  ").isEmpty())
        val destinations = mapOf(
            "工作区导览" to "00-01",
            "激活" to "01-01", "TDV 登录" to "01-03", "Rithmic" to "01-04",
            "无行情" to "13-01", "休市" to "13-02", "ETH" to "13-03", "断线重连" to "13-07",
            "API 限流" to "14-03", "缓存清理" to "14-04", "回放缓存" to "14-05", "导出诊断日志" to "14-06",
            "快捷键" to "15-01", "交易确认" to "15-04", "全屏" to "15-06", "多窗口" to "15-07",
            "减仓" to "09-09", "数量不符" to "09-13", "保护单数量不符" to "09-13",
            "待核对" to "09-14", "撤单" to "08-08", "换月" to "03-06", "PiNe" to "06-03",
            "设置" to "11-01", "改配色" to "11-02", "K 线颜色" to "11-03",
            "TiCks" to "11-04", "Ticks/金额切换" to "11-04", "风控" to "11-05",
            "品种限制" to "07-13", "冷静期" to "07-14", "硬冻结" to "07-15",
            "警报" to "12-01", "通知渠道" to "12-05", "警报没响" to "12-07",
            "平仓记录" to "10-08", "止损单位" to "11-06",
            "09-13" to "09-13", "自动手数" to "10-03",
            "Copy" to "16-01", "跟单" to "16-01", "跟单指南" to "16-01", "跟单组设置" to "16-02",
            "倍数跟单" to "16-03", "跟单组手数限制" to "16-06", "整组平仓" to "16-09",
            "交易风控与跟单互斥" to "16-11", "额度不足" to "16-12", "漏跟" to "16-13", "跟单日志" to "16-14",
            "必须设置止损才跟单" to "16-03", "跟单合约多选" to "16-04", "跟单连续合约" to "16-04",
            "跟随账户先平仓" to "16-10", "委托不明" to "16-13", "切换主账户" to "16-15",
            "切换到跟随账户" to "16-15", "持仓对照" to "16-15", "交易预览" to "16-16", "拖动止损" to "16-16",
        )
        destinations.forEach { (query, id) -> assertEquals(id, guide.search(query).first().id, query) }
        assertTrue(guide.search("自动手数").any { it.id == "07-09" })
        assertTrue(guide.search("跳过交易确认").any { it.id == "02-01" })
        assertTrue(guide.search("no result 918231").isEmpty())
        assertTrue(guide.topics.all { it.step.blocks.isNotEmpty() })
        assertTrue(guide.topics.all { "[[" !in it.body && "**" !in it.body })
        guide.topics.forEach { assertEquals(it.id, guide.search(it.id).first().id) }
    }

    @Test fun everyScreenshotIsReadable() = runBlocking {
        val images = readHelpManual().topics.flatMap { it.step.blocks }.filter { it.image != null }
        assertEquals(551, images.size)
        assertEquals(283, images.count { it.extra })
        assertEquals(522, images.distinctBy { it.image }.size)
        for (b in images.distinctBy { it.image }) {
            val img = Res.readBytes("$HELP_ROOT/${b.image}.png").decodeToImageBitmap()
            assertEquals(b.width, img.width)
            assertEquals(b.height, img.height)
        }
    }

    @Test fun resumeIsStableAndDoesNotStoreQueries() = runBlocking {
        val store = MemorySnapshotStore()
        val state = WorkspaceHelpState(HelpProgress(store))
        state.ensureBook()
        state.search("数量不符")
        state.read("09-13")
        state.record(checkNotNull(state.book?.find("09-13")))
        state.contents = true
        state.back()
        assertEquals("09-13", state.current)
        state.back()
        assertEquals("数量不符", state.query)
        state.read("11-05")
        state.follow("07-14")
        state.follow("07-15")
        state.back()
        assertEquals("07-14", state.current)
        state.back()
        assertEquals("11-05", state.current)
        state.follow("07-13")
        state.read("06-03", linked = true)
        assertFalse(state.hasPreviousTopic)
        state.back()
        assertEquals("", state.query)
        val restored = WorkspaceHelpState(HelpProgress(store))
        restored.ensureBook()
        assertEquals("09-13", restored.last)
        assertEquals(listOf("help-reading-v1"), store.keys())
        assertEquals("09-13", store.read("help-reading-v1"))
    }

    @Test fun badResourceOrReadOnlyDiskDoesNotBlockRecovery() = runBlocking {
        val disk = object : SnapshotStore {
            override fun read(key: String): String = error("unavailable")
            override fun write(key: String, value: String) = error("read-only")
        }
        var fail = true
        val state = WorkspaceHelpState(HelpProgress(disk)) {
            if (fail) error("missing guide")
            readHelpManual()
        }
        state.ensureBook()
        assertTrue(state.failed)
        fail = false
        state.ensureBook()
        assertFalse(state.failed)
        assertNull(state.last)
        state.record(checkNotNull(state.book?.find("04-06")))
        assertEquals("04-06", state.last)
    }

    @Test fun geometryPreservesChartAndOrder() {
        assertEquals(HelpPlacement(400.dp, true), helpPlacement(1359.dp, 334.dp, false, false, false, false))
        assertEquals(HelpPlacement(360.dp, true), helpPlacement(1215.dp, 286.dp, true, false, false, false))
        assertEquals(HelpPlacement(360.dp, false), helpPlacement(735.dp, 0.dp, true, true, false, false))
        assertFalse(helpPlacement(1199.dp, 300.dp, true, false, false, true).docked)
        assertFalse(helpPlacement(910.dp, 310.dp, false, false, true, false).docked)
    }

    @Test fun desktopReadsAndRestoresTheTradingWorkspace() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        runBlocking { runtime.tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        val prefs = runtime.desktopLayout.preferences.value
        fun awaitTag(id: String) = waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag(id).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("rail-help").assertIsDisplayed().performClick()
        awaitTag("help-chapter-02")
        onNodeWithTag("help-dock").assertIsDisplayed()
        capture("directory")
        onNodeWithTag("help-search").performTextInput("数量不符")
        onNodeWithTag("help-result-09-13").assertIsDisplayed().performClick()
        awaitTag("help-reader-09-13")
        onNodeWithTag("help-expand").performClick()
        onNodeWithTag("help-overlay").assertIsDisplayed()
        onNodeWithTag("help-toc-list").assertIsDisplayed()
        capture("expanded")
        onNodeWithTag("help-step-09-14").performScrollTo().performClick()
        onNodeWithTag("help-reader-09-14").assertIsDisplayed()
        onNodeWithTag("help-prev").performClick()
        onNodeWithTag("help-back-to-results").performClick()
        onNodeWithTag("help-search").assertTextContains("数量不符")
        onNodeWithTag("help-clear").performClick()
        onNodeWithTag("help-resume").performClick()
        onNodeWithTag("help-reader-09-13").assertIsDisplayed()
        onNodeWithTag("help-close").performClick()
        onNodeWithTag("help-center").assertDoesNotExist()
        onNodeWithTag("trading-chart").performKeyInput { pressKey(Key.F1) }
        awaitTag("help-center")
        onNodeWithTag("help-search").assertIsFocused()
        onNodeWithTag("help-search").performTextInput("换")
        onNodeWithTag("help-search").assertIsFocused().performTextInput("月")
        onNodeWithTag("help-result-03-06").assertIsDisplayed()
        onNodeWithTag("rail-help").performClick()
        onNodeWithTag("help-center").assertDoesNotExist()
        assertEquals(prefs, runtime.desktopLayout.preferences.value)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun customF1KeepsItsChartAction() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        runBlocking {
            runtime.tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE)
            assertTrue(runtime.tradingPreferences.setShortcuts(TradingShortcuts(mapOf(TradingAction.PRESET_3 to "F1"))))
            assertTrue(runtime.tradingPreferences.setKeyboardTrading(true))
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("trading-chart").performMouseInput { moveTo(center * 1.4f); press(); release() }
        waitForIdle()
        onNodeWithTag("trading-chart").performKeyInput { pressKey(Key.F1) }
        onNodeWithTag("help-center").assertDoesNotExist()
        onNodeWithTag("order-quantity").assertTextContains("3")
        onNodeWithTag("rail-help").performClick()
        onNodeWithTag("help-center").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun portraitOpensLinkedPicturesAndKeepsItsPlace() = runDesktopComposeUiTest(width = 800, height = 1280) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.15f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(800.dp, 1280.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("workspace-guide").assertIsDisplayed()
        onNodeWithTag("rail-help").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("help-chapter-02").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("workspace-guide").assertDoesNotExist()
        onNodeWithTag("help-overlay").assertIsDisplayed()
        onNodeWithTag("help-chapter-02").performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodes(hasTestTag("help-picture-0") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("help-picture-0").performScrollTo().performClick()
        onNodeWithTag("help-zoom-in").performClick()
        onNodeWithTag("help-photo-close").performClick()
        onNodeWithTag("help-next").performClick()
        onNodeWithTag("help-reader-02-02").assertIsDisplayed()
        capture("portrait")
        onNodeWithTag("help-scrim").performMouseInput { click(androidx.compose.ui.geometry.Offset(12f, 25f)) }
        onNodeWithTag("help-center").assertDoesNotExist()
        onNodeWithTag("workspace-guide").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun orderDraftAndSettingsSurviveContextHelp() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f),
                LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalApiExportRow provides { DesktopApiExportRow() },
            ) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        fun awaitTag(id: String) = waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag(id).fetchSemanticsNodes().isNotEmpty() }
        fun quantity() = onNodeWithTag("order-quantity").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        awaitTag("order-quantity")
        onNodeWithTag("quantity-increase").performClick()
        val draft = quantity()
        onNodeWithTag("help-order").assertIsDisplayed().performClick()
        awaitTag("help-reader-08-03")
        onNodeWithTag("help-close").performClick()
        assertEquals(draft, quantity())
        onNodeWithTag("help-watchlist").assertIsDisplayed().performClick()
        awaitTag("help-reader-03-06")
        onNodeWithTag("help-close").performClick()
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("settings-search").performTextReplacement("API 日志")
        onNodeWithTag("settings-export-api-log").assertIsDisplayed().assertHasClickAction()
        onNodeWithTag("help-settings").performClick()
        awaitTag("help-reader-11-01")
        onNodeWithTag("help-related-11-01-11-04").performScrollTo().performClick()
        awaitTag("help-reader-11-04")
        onNodeWithTag("help-return-topic").performClick()
        awaitTag("help-reader-11-01")
        onNodeWithTag("help-close").performClick()
        onNodeWithTag("settings-page").assertIsDisplayed()
        onNodeWithTag("settings-export-api-log").assertIsDisplayed()
        onNodeWithTag("close-settings").performClick()
        onNodeWithTag("open-alerts").performClick()
        onNodeWithTag("help-alerts").performClick()
        awaitTag("help-reader-12-01")
        onNodeWithTag("help-close").performClick()
        onNodeWithTag("alert-history").performClick()
        onNodeWithTag("help-alerts").performClick()
        awaitTag("help-reader-12-07")
        onNodeWithTag("help-close").performClick()
        onNodeWithTag("open-alerts").performClick()
        assertEquals(draft, quantity())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun continuousReadingTracksTheVisibleSectionAndOpensMoreImages() =
        runDesktopComposeUiTest(width = 400, height = 860) {
            val state = WorkspaceHelpState(HelpProgress(MemorySnapshotStore())).apply { read("00-01") }
            setContent { TradingTheme { HelpCenter(state, false, Modifier.requiredSize(400.dp, 860.dp)) } }
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("help-reader-00-01").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("help-reader-00-01").performScrollToIndex(1)
            onNodeWithTag("help-section-00-02").assertIsDisplayed()
            waitUntil(timeoutMillis = 5_000) { state.last == "00-02" }
            onNodeWithTag("help-toc").performClick()
            onNodeWithTag("help-step-00-03").performClick()
            onNodeWithTag("help-section-00-03").assertIsDisplayed()
            runOnIdle { state.read("03-01", linked = true) }
            onNodeWithTag("help-picture-26").assertDoesNotExist()
            onNodeWithTag("help-extra-03-01").performScrollTo().performClick()
            onNodeWithTag("help-picture-26").performScrollTo().assertIsDisplayed()
        }

    @Test fun unitAndAlertExamplesRunLocally() = runDesktopComposeUiTest(width = 360, height = 620) {
        setContent { TradingTheme {
            androidx.compose.foundation.layout.Column {
                HelpExample("11-04")
                HelpExample("12-02")
            }
        } }
        onNodeWithTag("help-example-quantity").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(3f) }
        onNodeWithTag("help-example-amount").assertTextContains("每手 +4 Ticks，合计 +6.00 美元")
        onNodeWithTag("help-example-alert").assertTextContains("「上穿」触发，「大于」未触发")
        onNodeWithTag("help-example-price-26241.25").performClick()
        onNodeWithTag("help-example-alert").assertTextContains("「上穿」触发，「大于」触发")
        onNodeWithTag("help-example-price-26239.75").performClick()
        onNodeWithTag("help-example-alert").assertTextContains("「上穿」未触发，「大于」未触发")
    }

    @Test fun warningLinksHaveDifferentTargets() = runDesktopComposeUiTest(width = 800, height = 600) {
        val help = WorkspaceHelpState(HelpProgress(MemorySnapshotStore()))
        var warning by mutableStateOf(ExitState.SIZE)
        setContent { TradingTheme {
            CompositionLocalProvider(LocalWorkspaceHelp provides help) { ProtectionHelp(warning) }
        } }
        onNodeWithTag("help-protection-09-13").performClick()
        assertEquals("09-13", help.current)
        runOnIdle { warning = ExitState.VERIFY }
        onNodeWithTag("help-protection-09-14").performClick()
        assertEquals("09-14", help.current)
        runOnIdle { warning = ExitState.BOTH }
        onNodeWithTag("help-protection-09-14").assertDoesNotExist()
    }

    private fun DesktopComposeUiTest.capture(name: String) {
        val out = File("../artifacts/help").apply { mkdirs() }
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(out, "$name.png"))
    }
}
