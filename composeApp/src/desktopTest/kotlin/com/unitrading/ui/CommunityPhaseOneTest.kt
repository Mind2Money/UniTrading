package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CommunityPhaseOneTest {
    private val requests=java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
    private val api=CommunityPine({7L}) { _,op,payload ->
        check(op=="pine-social")
        val req=Json.parseToJsonElement(payload.decodeToString()).jsonObject
        requests.add(req)
        when(req.getValue("op").jsonPrimitive.content) {
            "read"->"""{"phase":1,"limit":20,"me":{"name":"tester"},"profile":{"name":"tester"},"unread":2,
                "profiles":{"luna":{"nick":"日内笔记"}},"posts":[{"item":"n2","author":"luna","topics":["MNQ","日内交易"],
                "body":"今天只做计划内的回踩，复盘时再检查入场位置。","stamp":1798111220,"views":6}],
                "messages":[{"id":6,"kind":"like","author":"luna","item":"n2","stamp":1798111220,"seen":false}]}"""
            "unread"->"""{"unread":4}"""
            else->"""{"ok":true}"""
        }.encodeToByteArray()
    }
    private fun actions()=CommunityActions({},{}).also { it.pine=api; it.authorName={"tester"} }

    @Test fun tabCacheIsScopedToSession() = runBlocking {
        val tab=CommunityTabState()
        val feed=tab.get(api,7,"tester")
        feed.draft="保留内容"
        feed.read(SocialQuery())
        assertEquals("20",requests.single()["limit"]?.jsonPrimitive?.content)
        assertEquals(2,feed.unread)
        feed.poll()
        assertEquals(4,feed.unread)
        assertEquals("保留内容",tab.get(api,7,"tester").draft)
        assertEquals("",tab.get(api,8,"tester").draft)
        assertEquals("",tab.get(api,7,"different").draft)
    }

    @Test fun desktopTabReturnsToChartAndCanBeClosed() = runDesktopComposeUiTest(width=1440,height=860) {
        val broker=OfflineOrderBroker()
        val runtime=TradingRuntime(MemorySnapshotStore(),listOf(broker),includeDemoBrokers=false).apply { paused.value=true }
        val actions=actions()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f),
            LocalChartPlatform provides ChartPlatform.DESKTOP, LocalCommunity provides actions) { TradingScreen(runtime) } }
        onNodeWithTag("open-community").performScrollTo().performClick()
        waitUntil(timeoutMillis=12000){onAllNodesWithTag("social-compose").fetchSemanticsNodes().isNotEmpty()}
        onNodeWithTag("workspace-tab-community").assertIsDisplayed()
        onNodeWithTag("community-page-5").performClick()
        waitUntil(timeoutMillis=8000){onAllNodesWithText("赞了你的内容",substring=true).fetchSemanticsNodes().isNotEmpty()}
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("community-workspace").assertDoesNotExist()
        onNodeWithTag("workspace-tab-community").performClick()
        waitUntil(timeoutMillis=8000){onAllNodesWithText("赞了你的内容",substring=true).fetchSemanticsNodes().isNotEmpty()}
        onNodeWithTag("close-workspace-community").performClick()
        onNodeWithTag("workspace-tab-community").assertDoesNotExist()
        onNodeWithTag("trading-chart").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun portraitPost() = mobile(390,844)
    @Test fun landscapePost() = mobile(844,390)
    private fun mobile(w:Int,h:Int)=runDesktopComposeUiTest(width=w,height=h) {
        val broker=OfflineOrderBroker()
        val runtime=TradingRuntime(MemorySnapshotStore(),listOf(broker),includeDemoBrokers=false).apply { paused.value=true }
        val client=actions()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f),LocalChartPlatform provides ChartPlatform.ANDROID){
            TradingTheme { CommunityWorkspace(client,runtime,broker,"one",Modifier.fillMaxSize(),{},{}) }
        } }
        waitUntil(timeoutMillis=10000){onAllNodesWithTag("feed-n2").fetchSemanticsNodes().isNotEmpty()}
        onNodeWithTag("social-compose").assertIsDisplayed().performClick()
        onNodeWithTag("social-body").performScrollTo().performTextInput("复盘内容")
        onNodeWithTag("social-privacy-2").performScrollTo().performClick()
        onNodeWithTag("social-publish").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis=8000){requests.any{it["op"]?.jsonPrimitive?.content=="post"}}
        val post=requests.first{it["op"]?.jsonPrimitive?.content=="post"}
        assertEquals("self",post["visibility"]?.jsonPrimitive?.content)
        assertEquals("复盘内容",post["body"]?.jsonPrimitive?.content)
        assertFalse(post.containsKey("amount"))
        assertTrue(broker.placed.isEmpty())
    }
}
