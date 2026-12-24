package com.unitrading.chart.pine

import androidx.compose.ui.test.*
import com.unitrading.ui.*
import com.unitrading.app.*
import com.unitrading.chart.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PineAccessUiTest {
    private val sample = "//@version=6\nindicator(\"Example\")\nplot(close)"
    private val code = compilePine(sample)
    private var authorized = true
    private val gate = object : PineLicenses {
        override fun encode(script: PineScript) = "fixture"
        override suspend fun resolve(id: Long): PineScript = if (authorized) code else unavailablePine()
        override fun valid(id: Long, script: PineScript) = authorized
        override fun invalidate(id: Long) { authorized=false }
    }

    @Test fun publishRequiresChoiceThenManageInvites() = runDesktopComposeUiTest(width=380,height=640) {
        var grants=0
        val api=CommunityPine({1L}) { _,op,body ->
            when(op) {
                "pine-index" -> """{"items":[],"more":false}"""
                "pine-seal" -> {
                    val json=Json.parseToJsonElement(body.decodeToString()).jsonObject
                    check("source" !in json && json.getValue("access").jsonPrimitive.content == "invite")
                    """{"id":1,"mine":true,"author":"alice","title":"Example","access":"invite","allowed":true}"""
                }
                "pine-grant" -> { grants++; "OK" }
                "pine-members" -> """{"members":[{"username":"bobby","active":true,"expires":0}]}"""
                else -> error(op)
            }.encodeToByteArray()
        }.apply { protection=gate }
        setContent { TradingTheme { CommunityPinePanel(api,emptyList(),"",sample,false,true,{},add = {}) } }
        fun waitTag(tag:String) {
            waitUntil(timeoutMillis=15000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }
        waitTag("pine-upload")
        waitForIdle()
        onNodeWithTag("pine-upload").performClick()
        waitTag("pine-verify")
        onNodeWithTag("pine-verify").performScrollTo().performClick()
        waitTag("pine-mode-invite")
        onNodeWithTag("pine-publish").assertIsNotEnabled()
        onNodeWithTag("pine-mode-open").assertExists()
        onNodeWithTag("pine-mode-protected").assertExists()
        onNodeWithTag("pine-mode-invite").performScrollTo().performClick()
        onNodeWithTag("pine-publish").performScrollTo().performClick()
        waitTag("pine-username")
        onNodeWithTag("pine-source").assertDoesNotExist()
        onNodeWithTag("pine-username").performScrollTo().performTextInput("bobby")
        onNodeWithTag("pine-grant").performScrollTo().performClick()
        waitUntil(timeoutMillis=10000) { onAllNodesWithText("bobby").fetchSemanticsNodes().isNotEmpty() && grants == 1 }
        runOnIdle { assertEquals(1,grants) }
    }

    @Test fun deniedEntryNeverFetchesSource() = runDesktopComposeUiTest(width=340,height=480) {
        val api=CommunityPine({1L}) { _,op,_ ->
            check(op=="pine-index")
            """{"items":[{"id":5,"title":"Mine","access":"invite","mine":false,"author":"alice","allowed":false}],"more":false}""".encodeToByteArray()
        }.apply { protection=gate }
        setContent { TradingTheme { CommunityPinePanel(api,emptyList(),"","",false,true,{},add = {}) } }
        waitUntil(timeoutMillis=10000) { onAllNodesWithTag("pine-entry-5").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("pine-author-5",useUnmergedTree=true).assertTextContains("alice")
        onNodeWithTag("pine-entry-5").performClick()
        onNodeWithTag("pine-use").assertIsNotEnabled()
        onNodeWithTag("pine-source").assertDoesNotExist()
    }

    @Test fun onlyReferenceInSettingsAndPausedChartExpires() = runBlocking {
        val ref=LICENSED_PINE+"5"
        val disk=MemorySnapshotStore()
        val app=IndicatorController(disk)
        val state=ChartPineState(this)
        val before=activePineLicenses.value
        activePineLicenses.value=gate
        try {
            assertNull(app.pineLibrary.addPine(app,ref))
            assertTrue(app.pineLibrary.settings.value.scripts.isEmpty())
            assertEquals(ref,app.settings.value.indicators.last().pineSource)
            val candles=List(40) { Candle(1_700_000_000_000L+it*60000L, 100L,120L,90L,110L,1000L) }
            val input=ChartPineInput(candles,true,false,emptyMap(),null,emptySet(),emptyMap(),
                emptyList(),emptyMap(),emptyMap(),emptyList(),null,emptySet(),PineChartContext())
            val context=ChartPineState.Context("synthetic",Instrument("ES","Sample","Futures",2,25,500_000),Timeframe.M1,
                0,-1,null,false,false)
            val key=ChartPineState.Script("one",ref,emptyMap(),emptyMap())
            state.submit(context,listOf(key),setOf("one"),input)
            withTimeout(20_000) { state.snapshot.first { it.workers[key]?.run?.result!=null } }
            gate.invalidate(5)
            val end=withTimeout(5_000) { state.snapshot.first { it.workers[key]?.run?.error!=null } }
            assertNull(end.workers[key]?.run?.result)
        } finally {
            state.clear()
            activePineLicenses.value=before
        }
    }
}
