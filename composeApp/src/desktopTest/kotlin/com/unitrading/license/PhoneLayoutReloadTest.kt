package com.unitrading.license

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.cloud.*
import com.unitrading.ui.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PhoneLayoutReloadTest {
    @Test fun applyingSameChartPreservesFeedUntilScreenCloses() = runDesktopComposeUiTest(width=412,height=836) {
        val mock=OfflineOrderBroker(replaySymbols=true)
        var blurred=0
        val focus=mutableListOf<Pair<String,Timeframe?>>()
        val broker=object:BrokerPlugin by mock {
            override fun blurHistory() { blurred++ }
            override fun focusHistory(symbol:String,timeframe:Timeframe?,range:RangeSeries?) { focus += symbol to timeframe }
        }
        val store=MobileLayoutStore(MemorySnapshotStore())
        val runtime=TradingRuntime(store,listOf(broker),includeDemoBrokers=false).apply { paused.value=true }
        var mounted by mutableStateOf(true)
        setContent {
            if (mounted) CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingScreen(runtime)
            }
        }
        waitForIdle()
        val initial=focus.last()
        val initialBlurs=blurred
        val barStart=mock.watched.size
        val quoteStart=mock.quoteWatches.size
        val first=initial.first to checkNotNull(initial.second)
        assertTrue(mock.deliverBar(first,550050L))
        repeat(3) {
            runOnIdle {
                synchronized(store) {
                    val before=store.capture(0)
                    val src=CloudArchive(0,before)
                    val after=CloudArchive.decode(src.encode()).transplant("main","main",before,true)
                    store.install(0,before,after){runtime.reloadChartWorkspace(false)}
                }
            }
            waitForIdle()
            assertEquals(initial,focus.last())
            assertTrue(mock.deliverBar(first,550100L + it * 25L))
        }
        val interruptions=blurred-initialBlurs
        val emptyBars=mock.watched.drop(barStart).count{it.isEmpty()}
        val emptyQuotes=mock.quoteWatches.drop(quoteStart).count{it.isEmpty()}
        runOnIdle {
            synchronized(store) {
                val before=store.capture(0)
                val prefs="""{"lastTimeframeSeconds":60,"lastSymbols":{"offline-orders":"@MNQ"}}"""
                val src=CloudArchive(0,mapOf(CloudArchive.PREF to prefs))
                val after=CloudArchive.decode(src.encode()).transplant("main","main",before,true)
                store.install(0,before,after){runtime.reloadChartWorkspace(false)}
            }
        }
        waitForIdle()
        assertEquals("@MNQ",focus.last().first)
        val second="@MNQ" to checkNotNull(focus.last().second)
        assertEquals(60,second.second.seconds)
        assertTrue(mock.deliverBar(second,550250L))
        assertFalse(mock.deliverBar(first,550250L))
        runOnIdle { mounted=false }
        waitForIdle()
        assertEquals(initialBlurs+1,blurred)
        assertTrue(mock.placed.isEmpty())
        assertEquals(listOf(0,0,0),listOf(interruptions,emptyBars,emptyQuotes),"blur, empty bar requests, empty quote requests")
    }
}
