package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CommunityStudioTest {
    private val spec=Instrument("MES","MES","期货",2,tickSize=25,tickValueMicrosPerLot=1250000,quantityDecimals=0)
    private val start=1766044800000L
    private val trade=ClosedTrade("private-id","private-position","MES",Side.BUY,300,550000,551000,
        start+60_000,start+180_000,14_100_000,"do not disclose")
    private val frame=Timeframe.M1

    @Test fun reviewIsPrivateByDefaultAndOmitsBrokerIdentifiers() {
        val raw=reviewCard(trade,spec,frame)
        assertTrue(raw.quantity.isNotEmpty() && raw.pnl.isNotEmpty() && raw.prices.isNotEmpty())
        val minimal=raw.redacted()
        assertEquals(120L,minimal.at-minimal.start)
        val payload=Json.encodeToString(minimal)
        for(key in listOf("private","do not disclose","pnl","quantity","prices","account","reason","positionId"))
            assertFalse(payload.contains(key),key)
        assertTrue(reviewCard(trade.copy(netPnlMicros=null),spec,frame).pnl.isEmpty())
        assertEquals("方向待确认",reviewCard(trade.copy(directionKnown=false),spec,frame).side)
    }

    @Test fun geometryUsesOnlyVisibleBarsAndOptionalMarks() {
        val bars=List(4){i->Candle(start+60_000*i,550000,552000,549000,551000,7000000)}
        val raw=captureCard("MES",frame,bars,3,emptyList(),listOf(DoubleArray(4){550100.0}),listOf(trade))
        assertEquals(6,raw.markers.size)
        assertEquals(1,raw.studies.size)
        assertEquals(16,raw.bars.size)
        assertTrue(raw.bars.all {it in 0..1000})
        assertEquals(bars.last().timeMs/1000,raw.at)
        assertFalse(Json.encodeToString(raw).contains("private"))
        assertTrue(raw.redacted().markers.isEmpty())
        assertTrue(raw.redacted().studies.isEmpty())
        assertEquals(320,captureCard("MES",frame,List(120){bars[0]},119,emptyList(),emptyList(),emptyList()).bars.size)
    }

    @Test fun localDraftAndScriptIdentityAreScoped() {
        val store=MemorySnapshotStore()
        val runtime=TradingRuntime(store).apply {paused.value=true}
        runtime.communityDraft("alex","private")
        assertEquals("private",runtime.communityDraft("ALEX"))
        assertNull(runtime.communityDraft("mike"))
        runtime.communityDraft("alex","")
        assertNull(runtime.communityDraft("alex"))
        val other=Listing(3,"Daily",false,"open","alex")
        assertFalse(other.matchesCatalog("UT:s1","",false,"mike"))
        assertTrue(other.copy(id=1).matchesCatalog("UT:s1","",false,"mike"))
    }

    @Test fun appendDeduplicatesAndRestoresAfterProfile()=runBlocking {
        val api=CommunityPine({1L}){_,_,bytes->
            val q=Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val first=q["offset"]!!.jsonPrimitive.int==0
            val posts=if(first)listOf("n3","n2") else listOf("n2","n1")
            Json.encodeToString(SocialPage(phase=1,studio=true,limit=2,more=first,
                posts=posts.map {SocialPost(it,"alex")})).encodeToByteArray()
        }
        val feed=CommunityFeed(api,1L,"mike")
        feed.read(feed.route)
        feed.read(feed.route,append=true)
        assertEquals(listOf("n3","n2","n1"),feed.page.posts.map { it.item })
        feed.go(SocialQuery("profile",author="alex"),true)
        feed.back()
        feed.read(feed.route)
        assertEquals(3,feed.page.posts.size)
    }

    @Test fun confirmReviewPublishesOnlyPreviewAndNoOrder() = runDesktopComposeUiTest(width=1360,height=860) {
        val broker=OfflineOrderBroker()
        val runtime=TradingRuntime(MemorySnapshotStore(),listOf(broker),includeDemoBrokers=false).apply { paused.value=true }
        val requests=java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val bridge=CommunityBridge {}
        val uploads=java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val now=kotlin.time.Clock.System.now().toEpochMilliseconds()
        val closed=trade.copy(symbol=broker.spec.symbol,openedAtMs=now-360000,closedAtMs=now-60000)
        runBlocking { runtime.analyticsCache.update(broker.descriptor.id,"100",listOf(closed)) }
        bridge.review(HistoryRequest(broker,"100",closed,frame))
        val client=CommunityActions({},{}).also { a->
            a.authorName={"tester"}
            a.reportRenderer=::renderTradeImage
            a.pine=CommunityPine({7L}) { _,op,payload->
                if(op=="pine-media") {
                    uploads.add(payload)
                    return@CommunityPine "a".repeat(32).encodeToByteArray()
                }
                check(op=="pine-social")
                val req=Json.parseToJsonElement(payload.decodeToString()).jsonObject
                requests.add(req)
                when(req.getValue("op").jsonPrimitive.content) {
                    "read"->"""{"phase":1,"studio":true,"tradeImages":1,"limit":20,"me":{"name":"tester"},"posts":[{"item":"n2","author":"mike","body":"review demo"}]}"""
                    "unread"->"""{"unread":0}"""
                    "comments"->"""{"comments":[{"id":7,"author":"mike","body":"test thread","stamp":1700000000}]}"""
                    else->"""{"ok":true}"""
                }.encodeToByteArray()
            }
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f),LocalChartPlatform provides ChartPlatform.DESKTOP){
                TradingTheme { CommunityWorkspace(client,runtime,broker,"100",Modifier.fillMaxSize(),{},{},bridge=bridge) }
            }
        }
        waitUntil(timeoutMillis=15000){onAllNodesWithTag("social-publish").fetchSemanticsNodes().isNotEmpty()}
        fun posts()=requests.filter { it["op"]?.jsonPrimitive?.content=="post" }
        waitUntil(timeoutMillis=20000){onAllNodesWithTag("report-preview").fetchSemanticsNodes().isNotEmpty()}
        assertTrue(uploads.isEmpty() && posts().isEmpty())
        onNodeWithTag("social-body").performScrollTo().performTextInput("复盘记录")
        onNodeWithTag("social-publish").performClick()
        waitUntil(timeoutMillis=10000){posts().isNotEmpty()}
        val post=posts().single()
        assertEquals("UTR1\n",uploads.single().decodeToString(0,5))
        assertEquals("a".repeat(32),post.getValue("photos").jsonArray.single().jsonPrimitive.content)
        assertFalse("private" in post.toString())
        assertEquals("self",post.getValue("visibility").jsonPrimitive.content)
        assertEquals("review",post["card"]!!.jsonObject.getValue("kind").jsonPrimitive.content)
        assertFalse("quantity" in post.toString() || "prices" in post.toString() || "pnl" in post.toString())
        waitUntil(timeoutMillis=10000){onAllNodesWithTag("social-publish").fetchSemanticsNodes().isEmpty()}
        onNodeWithText("review demo").performScrollTo().performClick()
        waitUntil(timeoutMillis=10000){onAllNodesWithText("test thread").fetchSemanticsNodes().isNotEmpty()}
        onNodeWithText("动态详情").assertIsDisplayed()
        assertEquals(2,onAllNodesWithText("review demo").fetchSemanticsNodes().size)
        assertTrue(broker.placed.isEmpty())
    }
}
