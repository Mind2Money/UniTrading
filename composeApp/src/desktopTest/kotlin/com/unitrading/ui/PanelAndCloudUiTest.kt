package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.drawing.*
import com.unitrading.cloud.aliasKey
import com.unitrading.cloud.syncSelectedAliases
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PanelAndCloudUiTest {
    @Test fun desktop() = changePanel(ChartPlatform.DESKTOP,1480)
    @Test fun tablet() = changePanel(ChartPlatform.ANDROID,1000)
    private fun changePanel(platform: ChartPlatform, width: Int) = runDesktopComposeUiTest(width = width,height = 800) {
        val store = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(store,listOf(broker)).apply { paused.value = true }
        runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
        setContent { CompositionLocalProvider(LocalChartPlatform provides platform) { TradingScreen(runtime) } }
        assertEquals(DesktopOrderMode.RIGHT,runtime.tradingPreferences.desktopOrderMode.value)
        if (onAllNodesWithTag("desktop-order").fetchSemanticsNodes().isEmpty()) onNodeWithTag("rail-order").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()
        val bounds = onAllNodesWithTag("desktop-order").onFirst().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.left > width / 2, bounds.toString())
        onNodeWithTag("open-settings").performClick()
        if (platform == ChartPlatform.DESKTOP) onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
        onNodeWithTag("settings-order-mode-RIGHT").performScrollTo().assertIsSelected()
        onNodeWithTag("settings-order-mode-FLOATING").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.desktopOrderMode.value == DesktopOrderMode.FLOATING }
        assertEquals(DesktopOrderMode.FLOATING,TradingPreferencesController(store).desktopOrderMode.value)
        onNodeWithTag("close-settings").performClick()
        onNodeWithTag("rail-order").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun phone() = runDesktopComposeUiTest(width=400,height=800) {
        val runtime = TradingRuntime(MemorySnapshotStore(),listOf(OfflineOrderBroker())).apply { paused.value = true }
        var signed = false
        val actions = CommunityActions({ signed = true },{}).apply { mobile = true; aliasSync = { _,_,_ -> 0 } }
        setContent { CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.ANDROID,LocalCommunity provides actions) { TradingScreen(runtime) } }
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("aliases-true").assertIsDisplayed()
        onNodeWithTag("aliases-false").performClick()
        onNodeWithText("登录社区").assertExists()
        onNodeWithText("关闭").performClick()
        onNodeWithTag("nav-3").performClick()
        onNodeWithTag("settings-order-mode-RIGHT").assertDoesNotExist()
        onNodeWithTag("open-community").assertIsDisplayed().performClick()
        runOnIdle { assertTrue(signed) }
    }

    @Test fun badge() = runDesktopComposeUiTest {
        val actions = CommunityActions({},{})
        actions.drawingTemplates = AccountDrawingTemplates({ 5L }) { _,_ -> error("offline") }
        actions.names = mapOf("main" to "蓝红")
        actions.observe = { _,notify -> notify(true) }
        setContent { TradingTheme { CommunityLayoutButton(actions,"main") } }
        onNodeWithText("未保存",useUnmergedTree=true).assertDoesNotExist()
        onNodeWithTag("layout-unsaved",useUnmergedTree=true).assertIsDisplayed()
        val bounds = onNodeWithTag("chart-layout-settings").fetchSemanticsNode().boundsInRoot
        runOnIdle { actions.layoutSaving("main","蓝红",5,"saving") }
        onNodeWithTag("layout-saving",useUnmergedTree=true).assertIsDisplayed()
        runOnIdle { actions.layoutSaving("main","蓝红",5,"failed") }
        onNodeWithTag("layout-failed",useUnmergedTree=true).assertIsDisplayed()
        assertEquals(bounds,onNodeWithTag("chart-layout-settings").fetchSemanticsNode().boundsInRoot)
        runOnIdle { actions.names = emptyMap() }
        onNodeWithTag("layout-failed",useUnmergedTree=true).assertDoesNotExist()
    }

    @Test fun aliasReview() = runDesktopComposeUiTest(width = 360,height = 540) {
        val actions = CommunityActions({},{})
        actions.drawingTemplates = AccountDrawingTemplates({ 1L }) { _,_ -> error("offline") }
        val changes = (1..8).map { AliasChange("tradovate-test" to it.toString(),"本机$it","云端$it") }
        var writes = 0
        actions.aliasSync = { _,save,select ->
            if (save) { writes++; 1 } else select(changes)?.size?.also { writes += it } ?: -1
        }
        setContent { TradingTheme {
            AliasActions(phone = true) { actions.aliasRequest = it }
            actions.aliasRequest?.let { AliasManager(actions, it) }
        } }
        onNodeWithTag("aliases-true").assertIsDisplayed().performClick()
        onNodeWithTag("alias-cancel").performClick()
        onNodeWithTag("aliases-false").assertIsDisplayed().performClick()
        onNodeWithTag("aliases-select-all").performClick()
        onNodeWithTag("alias-apply").assertIsNotEnabled()
        onNodeWithTag("alias-cancel").performClick()
        runOnIdle { assertEquals(0,writes) }
        onNodeWithTag("aliases-false").performClick()
        onNodeWithTag("alias-apply").assertIsDisplayed().performClick()
        runOnIdle { assertEquals(8,writes) }
    }

    @Test fun aliases() = runBlocking {
        val offline = OfflineOrderBroker()
        val id = "tradovate-offline"
        val broker = object: BrokerPlugin by offline {
            override val descriptor = BrokerDescriptor(id,"offline","offline",true,BrokerEnvironment.REMOTE_DEMO)
        }
        val runtime = TradingRuntime(MemorySnapshotStore(),listOf(broker))
        val controller = runtime.accountAliases
        controller.setAccount(id,"100","Local")
        val reply = Json.encodeToString(mapOf(aliasKey("owner",id,"100") to "Cloud")).encodeToByteArray()
        assertEquals(0,syncSelectedAliases(runtime,"owner",false,{ true },{ emptySet() }) { reply })
        assertEquals("Local",controller.aliases.value.accounts[id]?.get("100"))
        var live = true
        assertFails { syncSelectedAliases(runtime,"owner",false,{ live },{ live = false; setOf(it.single().key) }) { reply } }
        assertEquals("Local",controller.aliases.value.accounts[id]?.get("100"))
        assertEquals(1,syncSelectedAliases(runtime,"owner",false,{ true },{ setOf(it.single().key) }) { reply })
        assertEquals("Cloud",controller.aliases.value.accounts[id]?.get("100"))
    }

    @Test fun templates() = runDesktopComposeUiTest(width=920,height=810) {
        val drawings = ChartDrawings(MemorySnapshotStore())
        val instrument = OfflineOrderBroker().spec
        drawings.bind(instrument.symbol)
        drawings.addHorizontalLine(DrawingPoint(1L,5500.0))
        val line = drawings.drawings.single()
        val red = DrawingDefaults.of(line.copy(style=line.style.copy(color="#FF0000")))
        val api = AccountDrawingTemplates({ 1L }) { _,_ ->
            Json.encodeToString(AccountDrawingTemplates.Page(line.tool.name,listOf(AccountDrawingTemplates.Entry("Cloud","a".repeat(24),red)))).encodeToByteArray()
        }
        val actions = CommunityActions({},{}).apply { drawingTemplates = api }
        runBlocking {
            drawings.templates.edit(line.tool,"Blue",null,red)
            drawings.templates.rename(line.tool,"Blue","Local",red)
        }
        drawings.openSettings(line.id)
        setContent { CompositionLocalProvider(LocalCommunity provides actions) { TradingTheme { DrawingSettingsDialog(drawings,instrument) } } }
        onNodeWithTag("drawing-templates").performClick()
        waitUntil(timeoutMillis = 8000) { onAllNodesWithTag("template-quick-true-0").fetchSemanticsNodes().isNotEmpty() &&
            onAllNodesWithTag("template-quick-false-0").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("template-quick-true-0").performClick()
        runOnIdle { assertEquals("#FF0000",drawings.drawings.single().style.color) }
        onNodeWithTag("drawing-settings-dismiss").performClick()
        runOnIdle { assertEquals(line,drawings.drawings.single()) }
    }
}
