package com.unitrading.license

import com.unitrading.app.*
import com.unitrading.cloud.CloudArchive
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.*

class LayoutDisplaySyncTest {
    private val key = CloudArchive.PREF
    private val custom = LayoutDisplay(false, ChartTimeZone.CHICAGO, TradingDayDividerSettings(visible = true),
        AxisColors(label = "#102030", priceLine = "#303A32"), candleKeys.associateWith { "#01234580" })
    private val base = ChartPreferences(lastTimeframeSeconds = 300, extraCharts = listOf(SavedChart("c1", timeframeSeconds = 60)),
        workspaceOrder = listOf("main", "c1"))
    private fun local(p: ChartPreferences) = mapOf(key to Json.encodeToString(p))
    private fun pc(p: ChartPreferences) = local(p).mapValues { it.value.encodeToByteArray() }
    private fun prefs(data: Map<String,ByteArray>) = Json.decodeFromString<ChartPreferences>(data.getValue(key).decodeToString()).also { it.validate() }

    @Test fun windowsToPhoneAndBackWithoutGlobalTheme() {
        val source = base.withDisplay("c1", custom).copy(selectedWorkspace = "c1")
        val packed = Tab.transplant(pc(source),emptyMap(),"main")
        val phone = CloudArchive.decode(Snapshot.encode(0,packed))
        val opened = phone.transplant("main","main",local(base),true)
        val loaded = Json.decodeFromString<ChartPreferences>(opened.getValue(key))
        assertEquals(custom,loaded.displayFor("main"))
        assertEquals(LayoutDisplay(),loaded.displayFor("c1"))
        val mobile = CloudArchive(0,opened).transplant("main","main",emptyMap(),true)
        val returned = Snapshot.decode(CloudArchive(0,mobile).encode()).files()
        assertFalse("theme-v1.json" in returned)
        val merged = prefs(Tab.append(returned,pc(base),"c2"))
        assertEquals(custom,merged.displayFor("c2"))
        assertEquals(LayoutDisplay(),merged.displayFor("c1"))
        assertEquals(LayoutDisplay(),merged.displayFor("main"))
        val replaced = prefs(Tab.transplant(returned, pc(base), "c1"))
        assertEquals(custom,replaced.displayFor("c1"))
        assertEquals(LayoutDisplay(),replaced.displayFor("main"))
    }
    @Test fun cloudDefaultsClearOldValuesOnlyInDestination() {
        val old = base.withDisplay("main",custom).withDisplay("c1",custom)
        val blank = pc(ChartPreferences(lastTimeframeSeconds=60))
        val result = prefs(Tab.transplant(blank,pc(old),"main"))
        assertEquals(LayoutDisplay(),result.displayFor("main"))
        assertEquals(custom,result.displayFor("c1"))
        val mobile = CloudArchive(0,local(ChartPreferences())).transplant("main","c1",local(old),true)
        val imported = Json.decodeFromString<ChartPreferences>(mobile.getValue(key))
        assertEquals(custom,imported.displayFor("main"))
        assertEquals(LayoutDisplay(),imported.displayFor("c1"))
    }
    @Test fun localReloadAndReusedTabNeverShareEdits() = runBlocking<Unit> {
        val files = MemorySnapshotStore()
        val state = ChartPreferencesController(files)
        assertTrue(state.apply(base))
        assertTrue(state.updateDisplay("main") { custom })
        assertTrue(state.updateDisplay("c1") { it.copy(chartTimeZone = ChartTimeZone.UTC_PLUS_14) })
        val restored = ChartPreferencesController(files).preferences.value
        assertEquals(custom, restored.displayFor("main"))
        assertEquals(LayoutDisplay(chartTimeZone=ChartTimeZone.UTC_PLUS_14),restored.displayFor("c1"))
        assertTrue(state.removeDisplay("c1"))
        assertTrue(state.updateDisplay("c1") { LayoutDisplay() })
        assertEquals(LayoutDisplay(), ChartPreferencesController(files).preferences.value.displayFor("c1"))
        assertFails { base.withDisplay("c1",custom.copy(candleColors=mapOf("PAGE" to "#012345"))).validate() }
    }
}
