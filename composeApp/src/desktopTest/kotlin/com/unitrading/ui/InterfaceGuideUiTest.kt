package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.AppUpdates
import com.unitrading.app.CredentialStore
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ReleasePackage
import com.unitrading.app.TradingPreferencesController
import com.unitrading.app.TradingRuntime
import com.unitrading.app.UiLanguage
import com.unitrading.app.UpdateCheck
import com.unitrading.app.UpdateInstall
import com.unitrading.app.UpdateProgress
import com.unitrading.broker.BrokerEnvironment
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.ContinuousContractBinding
import com.unitrading.broker.ContinuousContractOption
import com.unitrading.chart.drawing.DrawingTool
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class InterfaceGuideUiTest {
    private fun testWorkspace(
        width: Int, height: Int, platform: ChartPlatform, nativeTitle: Boolean = false, favorite: Boolean = true,
        block: DesktopComposeUiTest.(MemorySnapshotStore, OfflineOrderBroker, () -> Unit) -> Unit,
    ) = runDesktopComposeUiTest(width = width, height = height) {
        val store = MemorySnapshotStore()
        val broker = OfflineOrderBroker(replaySymbols = true)
        fun createRuntime() = TradingRuntime(store, listOf(broker)).apply {
            paused.value = true
            replayHistoryArchive = broker.replayArchive
        }
        var runtime by mutableStateOf(createRuntime())
        if (favorite) runtime.drawings.toggleFavorite(DrawingTool.TREND_LINE)
        val windows = FakePanelWindows()
        val title = DesktopTitleBarSlot().takeIf { nativeTitle }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform,
                LocalDesktopTitleBarSlot provides title,
                LocalPanelWindowHost provides windows.takeIf { platform == ChartPlatform.DESKTOP }) {
                Column(Modifier.requiredSize(width.dp, height.dp).testTag("guide-test-window")) {
                    if (title != null) {
                        Box(Modifier.height(40.dp).testTag("guide-test-title-row")) {
                            title.tabs?.let { tabs ->
                                WorkspaceTabStrip(tabs.tabs, tabs.selected, title::select, title::detach, title::close, title::reorder,
                                    canDetach = tabs.canDetach, touchSized = tabs.touchSized,
                                    onAdd = title::add, titleBarStyle = true, guideAnchors = tabs.guideAnchors)
                            }
                        }
                    }
                    Box(Modifier.weight(1f)) { key(runtime) { TradingScreen(runtime) } }
                }
            }
        }
        block(store, broker) { runOnIdle { runtime = createRuntime() } }
    }

    private fun DesktopComposeUiTest.guideBounds(
        tag: String, title: String, target: GuideTarget, host: String,
    ): Pair<Rect, Rect> {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        onNode(hasText(title) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).assertIsDisplayed()
        val bubble = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val viewport = onNodeWithTag(host).fetchSemanticsNode().boundsInRoot
        val control = onNode(SemanticsMatcher.expectValue(GuideAnchorTargetKey, target), useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(bubble.left >= viewport.left - 1 && bubble.top >= viewport.top - 1 &&
            bubble.right <= viewport.right + 1 && bubble.bottom <= viewport.bottom + 1,
            "$title card $bubble outside $host $viewport")
        val xGap = maxOf(control.left - bubble.right, bubble.left - control.right)
        val yGap = maxOf(control.top - bubble.bottom, bubble.top - control.bottom)
        assertTrue((xGap in 0f..16f && yGap < 0f) || (yGap in 0f..16f && xGap < 0f),
            "$title card $bubble must sit beside $target $control")
        return bubble to control
    }

    private fun DesktopComposeUiTest.showMarket() {
        if (onAllNodesWithTag("market-refresh").fetchSemanticsNodes().isEmpty()) {
            onNodeWithTag("rail-market").performClick()
        }
    }

    @Test fun everyDesktopStepFollowsItsControlIncludingTheNativeTitleStrip() =
        testWorkspace(1260, 790, ChartPlatform.DESKTOP, nativeTitle = true) { store, broker, restart ->
            val tag = "workspace-guide"
            fun next() { onNodeWithTag("$tag-next").performClick() }
            fun check(title: String, target: GuideTarget) = guideBounds(tag, title, target, "guide-test-window")
            check("认识主界面", GuideTarget.CHART)
            showMarket()
            next()
            check("切换交易账户", GuideTarget.ACCOUNT)
            onNodeWithText("「平台」切换已连接的登录", substring = true).assertIsDisplayed()
            next()
            val (marketCard, marketHeader) = check("行情与自选", GuideTarget.MARKET)
            assertTrue(marketCard.top >= marketHeader.bottom && marketCard.width <= marketHeader.width + 1f)
            onNodeWithTag("market-add").assertIsDisplayed()
            onNodeWithTag("market-refresh").assertIsDisplayed()
            onNodeWithText("重新核对自选中连续合约", substring = true).assertIsDisplayed()
            onNodeWithTag("market-add").performTouchInput { click() }
            check("行情与自选", GuideTarget.MARKET)
            onNodeWithTag("market-back").performClick()
            next()
            check("修改绑定合约", GuideTarget.MARKET)
            onNodeWithText("右键点击或长按 Tradovate 连续合约", substring = true).assertIsDisplayed()
            onNodeWithText("已有持仓和挂单不变", substring = true).assertIsDisplayed()
            next()
            check("周期与 Range K", GuideTarget.INTERVAL)
            onNodeWithText("10r 表示 10 个最小价格跳动", substring = true).assertIsDisplayed()
            next()
            check("图表工具", GuideTarget.CHART)
            next()
            check("创建和管理警报", GuideTarget.ALERTS)
            onNodeWithText("MNQ 设置 26600", substring = true).assertIsDisplayed()
            next()
            check("绘图工具", GuideTarget.DRAWINGS)
            next()
            check("收藏工具栏", GuideTarget.FAVORITES)
            next()
            check("图表标签页", GuideTarget.TABS)
            next()
            check("弹出与收回标签", GuideTarget.TAB_DETACH)
            next()
            check("展开与收起面板", GuideTarget.PANELS)
            onNodeWithTag("$tag-next").performTouchInput { click() }
            onNodeWithTag(tag).assertDoesNotExist()
            waitUntil(timeoutMillis = 5_000) { InterfaceGuide.WORKSPACE in TradingPreferencesController(store).preferences.value.viewedGuides }
            restart()
            onNodeWithTag(tag).assertDoesNotExist()
            onNodeWithTag("open-settings").performScrollTo().performClick()
            onNodeWithTag("settings-nav-SETTINGS_OTHER").performScrollTo().performClick()
            onNodeWithTag("settings-interface-guide").performScrollTo().performClick()
            onNodeWithTag("settings-workspace-guide").performClick()
            check("切换交易账户", GuideTarget.ACCOUNT)
            showMarket()
            next()
            next()
            check("修改绑定合约", GuideTarget.MARKET)
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun everyTabletStepFollowsItsControlAndMarketCardMovesWhenPanelCloses() =
        testWorkspace(960, 740, ChartPlatform.IOS, favorite = false) { _, _, _ ->
            val tag = "workspace-guide"
            fun next() { onNodeWithTag("$tag-next").performClick() }
            fun check(title: String, target: GuideTarget) = guideBounds(tag, title, target, "guide-test-window")
            showMarket()
            next()
            check("切换交易账户", GuideTarget.ACCOUNT)
            onNodeWithText("点右上方账户栏", substring = true).assertIsDisplayed()
            next()
            check("行情与自选", GuideTarget.MARKET)
            onNodeWithTag("rail-market").performClick()
            check("行情与自选", GuideTarget.PANELS)
            onNodeWithTag("rail-market").performClick()
            check("行情与自选", GuideTarget.MARKET)
            next()
            check("修改绑定合约", GuideTarget.MARKET)
            onNodeWithText("右键点击或长按 Tradovate 连续合约", substring = true).assertIsDisplayed()
            onNodeWithText("已有持仓和挂单不变", substring = true).assertIsDisplayed()
            next()
            check("周期与 Range K", GuideTarget.INTERVAL)
            next()
            check("图表工具", GuideTarget.CHART)
            next()
            check("创建和管理警报", GuideTarget.ALERTS)
            onNodeWithText("MNQ 设置 26600", substring = true).assertIsDisplayed()
            next()
            check("绘图工具", GuideTarget.DRAWING_TOGGLE)
            onNodeWithTag("chart-drawing-tools").performClick()
            check("绘图工具", GuideTarget.DRAWINGS)
            onNodeWithTag("chart-drawing-tools").performClick()
            next()
            check("收藏工具栏", GuideTarget.DRAWING_TOGGLE)
            next()
            check("图表标签页", GuideTarget.TABS)
            next()
            check("展开与收起面板", GuideTarget.PANELS)
            onNodeWithText("弹出与收回标签").assertDoesNotExist()
            next()
            onNodeWithTag(tag).assertDoesNotExist()
        }

    @Test fun bindingTourHighlightsAnEligibleRowWithoutChangingTheAccount() =
        runDesktopComposeUiTest(width = 1360, height = 860) {
            val offline = OfflineOrderBroker(replaySymbols = true)
            var reads = 0
            var binds = 0
            val plugin = object : BrokerPlugin by offline, ContinuousContractBinding {
                override val continuousContractBinding: ContinuousContractBinding get() = this
                override suspend fun continuousContractOptions(symbol: String): List<ContinuousContractOption> {
                    reads++
                    return listOf(ContinuousContractOption("MESZ6", 4_102_444_800_000L))
                }
                override suspend fun bindContinuousContract(symbol: String, contract: String) { binds++ }
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin)).apply { paused.value = true }
            runtime.marketWatch.update(plugin.descriptor.id, listOf("@MES"))
            runBlocking { runtime.tradingPreferences.setLanguage(UiLanguage.ENGLISH) }
            setContent { Box(Modifier.fillMaxSize().testTag("guide-test-window")) { TradingScreen(runtime) } }
            showMarket()
            val tag = "workspace-guide"
            repeat(3) { onNodeWithTag("$tag-next").performClick() }
            guideBounds(tag, "Change the bound contract", GuideTarget.CONTRACT_BINDING, "guide-test-window")
            onNodeWithText("Existing positions and working orders stay unchanged", substring = true).assertIsDisplayed()
            runOnIdle { assertTrue(reads == 0 && binds == 0 && offline.placed.isEmpty()) }
            onNodeWithTag("symbol-@MES").performMouseInput {
                moveTo(center); press(MouseButton.Secondary); release(MouseButton.Secondary)
            }
            onNodeWithTag("binding-option-MESZ6").assertIsDisplayed()
            onNodeWithTag("binding-confirm").assertIsNotEnabled().assertTextContains("Confirm binding")
            onNodeWithText("Cancel").performClick()
            onNodeWithTag("$tag-back").performClick()
            onNodeWithTag("$tag-next").performClick()
            onNodeWithTag("$tag-skip").performClick()
            runOnIdle { assertTrue(reads == 1 && binds == 0 && offline.placed.isEmpty()) }
        }

    @Test fun compactDesktopTourUsesTheCompactNavigationAndCanFinish() =
        testWorkspace(860, 590, ChartPlatform.DESKTOP) { _, _, _ ->
            val tag = "workspace-guide"
            onNodeWithTag("$tag-next").performClick()
            val steps = listOf(
                "切换交易账户" to GuideTarget.ACCOUNT,
                "行情与自选" to GuideTarget.PANELS,
                "修改绑定合约" to GuideTarget.PANELS,
                "周期与 Range K" to GuideTarget.INTERVAL,
                "图表工具" to GuideTarget.CHART,
                "创建和管理警报" to GuideTarget.ALERTS,
                "绘图工具" to GuideTarget.DRAWINGS,
                "收藏工具栏" to GuideTarget.FAVORITES,
                "紧凑窗口导航" to GuideTarget.PANELS,
            )
            steps.forEach { (title, target) ->
                guideBounds(tag, title, target, "guide-test-window")
                onNodeWithTag("$tag-next").performClick()
            }
            onNodeWithTag(tag).assertDoesNotExist()
        }

    @Test fun settingsTourScrollsToEachSectionAndCanBeReopenedFromTheBottom() =
        runDesktopComposeUiTest(width = 540, height = 570) {
            val store = MemorySnapshotStore()
            val credentials = object : CredentialStore {
                override suspend fun read(): String? = null
                override suspend fun write(value: String) {}
                override suspend fun clear() {}
            }
            val updates = object : AppUpdates {
                override val currentVersion = "1.8.5"
                override val install = UpdateInstall.MANUAL
                override val check = MutableStateFlow<UpdateCheck>(UpdateCheck.Idle)
                override val checkedAtMs = MutableStateFlow<Long?>(null)
                override val progress = MutableStateFlow<UpdateProgress>(UpdateProgress.Idle)
                override fun checkNow() {}
                override fun start(release: ReleasePackage) {}
                override fun cancel() {}
                override fun finish() {}
            }
            val runtime = TradingRuntime(store, credentialStore = credentials, includeDemoBrokers = true)
            runtime.livePnl.available.value = true
            val plugin = runtime.registry.state.value.first { it.descriptor.environment == BrokerEnvironment.LOCAL_DEMO }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme {
                        SettingsPage(runtime, plugin, plugin.accounts.first().id, plugin.market.value, false,
                            onBroker = {}, onAccount = {}, onTheme = {}, onActivity = {}, onConnect = {}, onDisconnect = {},
                            onForgotten = {}, onSync = {}, onReset = {}, modifier = Modifier.fillMaxSize(),
                            updates = updates, showDesktopExitSetting = true, showReplayCache = true,
                            onWorkspaceGuide = {}, onReplayGuide = {})
                    }
                }
            }
            val tag = "settings-guide-details"
            onNodeWithTag("settings-guide-intro").assertIsDisplayed()
            onNodeWithTag("settings-guide-start").performClick()
            val sections = listOf(
                "账户与连接" to GuideTarget.SETTINGS_ACCOUNT,
                "已保存的登录" to GuideTarget.SETTINGS_LOGINS,
                "交易" to GuideTarget.SETTINGS_TRADING,
                "子账户风控" to GuideTarget.SETTINGS_RISK,
                "外观与图表" to GuideTarget.SETTINGS_APPEARANCE,
                "保存布局" to GuideTarget.SETTINGS_LAYOUT,
                "通知" to GuideTarget.SETTINGS_NOTIFICATIONS,
                "本地模拟" to GuideTarget.SETTINGS_DEMO,
                "关于与更新" to GuideTarget.SETTINGS_UPDATES,
                "其他" to GuideTarget.SETTINGS_OTHER,
            )
            sections.forEach { (title, target) ->
                guideBounds(tag, title, target, "settings-page")
                if (target == GuideTarget.SETTINGS_APPEARANCE) {
                    onNodeWithText("回放 K 线缓存有独立的保留和清理设置", substring = true).assertIsDisplayed()
                }
                onNodeWithTag("$tag-next").performClick()
            }
            onNodeWithTag(tag).assertDoesNotExist()
            waitUntil(timeoutMillis = 5_000) { InterfaceGuide.SETTINGS in TradingPreferencesController(store).preferences.value.viewedGuides }
            onNodeWithTag("settings-guide-intro").assertDoesNotExist()
            onNodeWithTag("settings-interface-guide").performScrollTo().performClick()
            onNodeWithTag("settings-settings-guide").performClick()
            guideBounds(tag, "账户与连接", GuideTarget.SETTINGS_ACCOUNT, "settings-page")
            onNodeWithTag("$tag-next").performClick()
            guideBounds(tag, "已保存的登录", GuideTarget.SETTINGS_LOGINS, "settings-page")
            onNodeWithTag("$tag-next").performClick()
            guideBounds(tag, "交易", GuideTarget.SETTINGS_TRADING, "settings-page")
            onNodeWithTag("$tag-back").performClick()
            guideBounds(tag, "已保存的登录", GuideTarget.SETTINGS_LOGINS, "settings-page")
            onNodeWithTag("$tag-back").performClick()
            guideBounds(tag, "账户与连接", GuideTarget.SETTINGS_ACCOUNT, "settings-page")
            onNodeWithTag("$tag-skip").performClick()
            onNodeWithTag(tag).assertDoesNotExist()
        }

    private fun checkPhone(width: Int, height: Int) =
        testWorkspace(width, height, ChartPlatform.ANDROID) { _, _, _ ->
            onNodeWithTag("trading-chart").assertExists()
            onNodeWithTag("workspace-guide").assertDoesNotExist()
            onNodeWithTag("nav-3").performClick()
            onNodeWithTag("settings-interface-guide").assertDoesNotExist()
            onNodeWithTag("settings-guide-intro").assertDoesNotExist()
        }

    @Test fun portraitPhoneOmitsTheGuide() = checkPhone(400, 760)
    @Test fun landscapePhoneOmitsTheGuide() = checkPhone(760, 400)

    @Test fun everyReplayStepFollowsItsControlAndUsesTheExpandButtonWhenCollapsed() =
        testWorkspace(1260, 790, ChartPlatform.DESKTOP) { store, broker, _ ->
            onNodeWithTag("workspace-guide-skip").performClick()
            onNodeWithTag("open-historical-replay").performScrollTo().performClick()
            val setup = "replay-setup-guide"
            val (productCard, productPicker) = guideBounds(setup, "选择连续合约", GuideTarget.REPLAY_PRODUCTS, "replay-setup")
            assertTrue(productCard.bottom <= productPicker.top, "The contract callout leaves the date fields below it accessible.")
            onNodeWithTag("replay-assets").performClick()
            onNodeWithTag("$setup-next").performClick()
            guideBounds(setup, "选择回放日期", GuideTarget.REPLAY_DATES, "replay-setup")
            onNodeWithTag("replay-random-dates").assertIsDisplayed()
            onNodeWithTag("$setup-next").performClick()
            onNodeWithTag(setup).assertDoesNotExist()
            val controls = "replay-controls-guide"
            onNodeWithTag(controls).assertDoesNotExist()
            onNodeWithTag("replay-begin").performScrollTo().performClick()
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag(controls).fetchSemanticsNodes().isNotEmpty() }
            fun next() { onNodeWithTag("$controls-next").performClick() }
            fun check(title: String, target: GuideTarget) = guideBounds(controls, title, target, "historical-replay")
            check("回放时间", GuideTarget.REPLAY_CLOCK)
            onNodeWithTag("replay-fullscreen").performClick()
            onNodeWithTag(controls).assertDoesNotExist()
            onNodeWithTag("replay-fullscreen").performClick()
            check("回放时间", GuideTarget.REPLAY_CLOCK)
            next()
            check("播放和单步", GuideTarget.REPLAY_PLAY)
            onNodeWithTag("replay-controls-collapse").performClick()
            check("播放和单步", GuideTarget.REPLAY_CONTROLS)
            onNodeWithTag("replay-controls-collapse").performClick()
            check("播放和单步", GuideTarget.REPLAY_PLAY)
            next()
            check("速度和步长", GuideTarget.REPLAY_PACE)
            next()
            check("回放布局", GuideTarget.REPLAY_LAYOUT)
            next()
            check("重新开始与保存", GuideTarget.REPLAY_RESTART)
            next()
            onNodeWithTag(controls).assertDoesNotExist()
            onNodeWithTag("replay-close").performClick()
            onNodeWithTag("historical-replay").assertDoesNotExist()
            waitUntil(timeoutMillis = 5_000) {
                TradingPreferencesController(store).preferences.value.viewedGuides.containsAll(
                    setOf(InterfaceGuide.WORKSPACE, InterfaceGuide.REPLAY_SETUP, InterfaceGuide.REPLAY_CONTROLS))
            }
            onNodeWithTag("open-historical-replay").performScrollTo().performClick()
            onNodeWithTag(setup).assertDoesNotExist()
            onNodeWithText("取消").performScrollTo().performClick()
            onNodeWithTag("open-settings").performScrollTo().performClick()
            onNodeWithTag("settings-nav-SETTINGS_OTHER").performScrollTo().performClick()
            onNodeWithTag("settings-interface-guide").performScrollTo().performClick()
            onNodeWithTag("settings-replay-guide").performClick()
            guideBounds(setup, "选择连续合约", GuideTarget.REPLAY_PRODUCTS, "replay-setup")
            assertTrue(broker.placed.isEmpty())
        }
}
