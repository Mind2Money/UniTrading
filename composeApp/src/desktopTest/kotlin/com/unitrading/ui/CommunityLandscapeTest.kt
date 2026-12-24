package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CommunityLandscapeTest {
    @Test fun remoteSnapshotsUseOnlyRealizedAndCanRankWithoutProof() {
        val now = 1800000000000L
        val child = AccountInfo("private-number", "private-name")
        val data = AccountSnapshot(child.id, 900000000, dailyPnl = DailyPnl(845000000, 65000000, 780000000, updatedAtMs = now))
        for (env in listOf(BrokerEnvironment.RITHMIC_LIVE, BrokerEnvironment.RITHMIC_TEST,
            BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.LIVE, BrokerEnvironment.REMOTE_DEMO)) {
            val draft = assertNotNull(socialSnapshot(env, child, data, now, true))
            assertEquals(if (env.live) "live" else "eval", draft.board)
            assertEquals(if (env.name.startsWith("RITHMIC")) "Rithmic" else "Tradovate", draft.origin)
            val post = draft.publish("", "", true, true)
            assertEquals(65000000L, post.getValue("amount").jsonPrimitive.long)
            assertTrue(post.getValue("rank").jsonPrimitive.boolean)
            assertFalse(post.containsKey("verified"))
            assertFalse(post.toString().contains("private-"))
            assertFalse(draft.publish("", "", false, true).getValue("rank").jsonPrimitive.boolean)
            assertFalse(draft.publish("", "", true, false).getValue("rank").jsonPrimitive.boolean)
            assertFalse(draft.copy(amount = -1L).eligible(true))
            assertFalse(draft.copy(ccy = "EUR").eligible(true))
            assertNull(socialSnapshot(env, child, data, now, false))
            assertNull(socialSnapshot(env, child, data.copy(accountId = "other"), now, true))
            assertNull(socialSnapshot(env, child, data.copy(dailyPnl = null), now, true))
            assertNull(socialSnapshot(env, child, data, now + 86400001L, true))
        }
        assertFalse(assertNotNull(socialSnapshot(BrokerEnvironment.LOCAL_DEMO, child, data, now, true))
            .copy(amount = 1200000).eligible(true))
    }

    @Test fun leftSideIsSavedAcrossRestarts() = runBlocking {
        val store = MemorySnapshotStore()
        val settings = TradingPreferencesController(store)
        assertFalse(settings.preferences.value.landscapeLeft)
        settings.setLandscapeLeft(true)
        assertTrue(TradingPreferencesController(store).preferences.value.landscapeLeft)
        settings.setLandscapeLeft(false)
        assertFalse(TradingPreferencesController(store).preferences.value.landscapeLeft)
    }

    @Test fun phoneTabsHandAndChart() = runDesktopComposeUiTest(width = 844, height = 390) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false)
        runtime.paused.value = true
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingScreen(runtime)
            }
        }
        fun tap(tag: String) { onNodeWithTag(tag).assertIsDisplayed().performClick(); waitForIdle() }
        waitForIdle()
        tap("wide-return")
        tap("nav-4")
        tap("wide-hide-assets")
        tap("wide-switch-hand")
        waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.landscapeLeft }
        assertTrue(onNodeWithTag("mobile-navigation").fetchSemanticsNode().boundsInRoot.left < 5f)
        tap("nav-0")
        tap("wide-find")
        onNodeWithTag("market-search").assertIsDisplayed()
        tap("nav-3")
        onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performScrollTo().performClick()
        tap("landscape-mode-1")
        waitUntil(timeoutMillis = 5000) { !runtime.tradingPreferences.preferences.value.landscapeLeft }
        assertTrue(onNodeWithTag("mobile-navigation").fetchSemanticsNode().boundsInRoot.left > 700f)
        tap("nav-1")
        onNodeWithTag("open-order").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun desktopBoardShowsUnverifiedRithmic() = runDesktopComposeUiTest(width = 1230, height = 690) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false)
        runtime.paused.value = true
        val actions = CommunityActions({}, {}).apply {
            authorName = { "tester" }
            pine = CommunityPine({ 9L }) { _, op, payload ->
                check(op == "pine-social")
                val rank = Json.parseToJsonElement(payload.decodeToString()).jsonObject["page"]?.jsonPrimitive?.content == "rank"
                if (rank) """{"me":{"name":"tester"},"posts":[{"item":"d1","place":1,"author":"luna","origin":"Rithmic","board":"eval","amount":125000000,"rank":true,"verified":false}]}""".encodeToByteArray()
                else """{"me":{"name":"tester"}}""".encodeToByteArray()
            }
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                CommunityWorkspace(actions, runtime, broker, "child", Modifier.fillMaxSize(), {}, {})
            }
        }
        onNodeWithTag("community-page-3").performClick()
        waitUntil(timeoutMillis = 6000) { onAllNodesWithTag("rank-d1").fetchSemanticsNodes().isNotEmpty() }
        onNode(hasText("暂未核验") and hasAnyAncestor(hasTestTag("rank-d1")), useUnmergedTree = true).assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }
}
