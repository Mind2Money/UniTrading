package com.unitrading.license

import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.cloud.*
import com.unitrading.ui.*
import kotlinx.serialization.json.Json
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DeviceLayoutsTest {
    private val disk = MemorySnapshotStore()
    private val store = DeviceLayouts(disk)
    private val file = "chart-v1"
    private val prefs = ChartPreferences(lastTimeframeSeconds=300,extraCharts=listOf(SavedChart("c1",timeframeSeconds=60)),
        workspaceOrder=listOf("main","c1"))

    @Test fun namedCopyIndependentFromCloudAndBroker() {
        disk.write(file,Json.encodeToString(prefs))
        disk.write("account-risk-v1","do-not-copy")
        store.save("c1","趋势",false,false)
        store.bind("c1","趋势")
        val reopened = DeviceLayouts(disk)
        assertEquals("趋势",reopened.links()["c1"])
        val after = reopened.open("main","趋势",true).second
        val result = Json.decodeFromString<ChartPreferences>(after.getValue(CloudArchive.PREF))
        assertEquals(60,result.lastTimeframeSeconds)
        assertEquals(1,result.extraCharts.size)
        assertEquals("do-not-copy",disk.read("account-risk-v1"))
        assertEquals(setOf(CloudArchive.PREF),after.keys)
        assertEquals(setOf(CloudArchive.PREF),MobileLayoutStore(disk).capture(3).keys)
        assertFails { reopened.save("main","趋势",false,false) }
        reopened.save("main","趋势",false,true)
        val replaced = Json.decodeFromString<ChartPreferences>(store.open("c1","趋势",false).second.getValue(CloudArchive.PREF))
        assertEquals(300,replaced.extraCharts.single().timeframeSeconds)
        reopened.delete("趋势")
        assertTrue(reopened.links().isEmpty())
        assertTrue(reopened.names().isEmpty())
    }

    @Test fun savedSplitOverridesLaterEditsAndRebasesTheOrderFlowIndicatorStack() {
        val controls = FlowControls().apply {
            tab = FlowTool.BUBBLES
            minimum = 75
            bubble = bubble.copy(transparency = 63, deltaFraction = .29f, cvdCandles = true)
            studies.toggle("DELTA")
            zones = zones.copy(upper = zones.upper.copy(minimum = 150))
        }
        val view = ChartFlowView("NQ", controls.viewSettings())
        val studies = ChartStudyPanes(mapOf("rsi" to .27f), setOf("rsi"))
        val split = prefs.copy(workspaceLayouts = mapOf("c1" to "TWO_COLUMNS"),
            workspaceCells = listOf(SavedChart("c1s1", mapOf("demo" to "NQH7"), 60)),
            chartStudyPanes = mapOf("c1" to studies), chartOrderFlows = mapOf("c1s1" to view))
        disk.write(file, Json.encodeToString(split))
        val runtime = TradingRuntime(disk)
        val stack = runtime.indicatorsForChart(flowToolsId("c1s1", "c1s1"))
        val original = IndicatorSettings(listOf(com.unitrading.chart.IndicatorConfig("rsi",
            com.unitrading.chart.IndicatorKind.RSI, params = mapOf("period" to 6.0))))
        kotlinx.coroutines.runBlocking { assertTrue(stack.apply(original)) }
        store.save("c1", "盘中", false, false)
        controls.minimum = 999
        controls.studies.toggle("DELTA")
        kotlinx.coroutines.runBlocking { assertTrue(stack.apply(IndicatorSettings())) }
        disk.write(file, Json.encodeToString(prefs))
        val opened = store.open("main", "盘中", false).second
        val restored = MemorySnapshotStore()
        opened.forEach { (key, data) -> restored.write(key.removeSuffix(".json"), data) }
        val fresh = TradingRuntime(restored)
        val saved = fresh.chartPreferences.preferences.value
        assertEquals("TWO_COLUMNS", saved.workspaceLayouts["main"])
        assertEquals(studies, saved.studyPanesFor("main"))
        assertEquals(setOf("split1"), saved.chartOrderFlows.keys)
        controls.restoreSettings(saved.chartOrderFlows.getValue("split1").settings)
        assertEquals(view.settings, controls.viewSettings())
        assertEquals(original, fresh.indicatorsForChart(flowToolsId("split1", "split1")).settings.value)
        assertTrue(fresh.indicatorsForChart("split1").settings.value.indicators.isEmpty())
    }

    @Test fun invalidNameAndCorruptDataNeverReplaceWorkspace() {
        disk.write(file,Json.encodeToString(prefs))
        listOf("../test","  ","x/","abc\\xyz").forEach { name -> assertFails { store.save("main",name,false,false) } }
        disk.write("device-layout-v1-Bad","""{"chart-v1.json":"{}","account-risk-v1.json":"x"}""")
        assertFails { store.open("main","Bad",false) }
        assertEquals(Json.encodeToString(prefs),disk.read(file))
    }

    private fun saveUi(signedIn: Boolean) = runDesktopComposeUiTest(width=440,height=660) {
        disk.write(file,Json.encodeToString(prefs))
        val runtime=TradingRuntime(disk)
        var sessions=0
        var cloud=0
        runtime.desktopLayoutTarget={"main"}
        runtime.desktopWorkspaceSaver={sessions++;true}
        val actions=CommunityActions({cloud++},{cloud++}).apply {
            pine = CommunityPine({if(signedIn) 1L else null}) { _,_,_ -> cloud++;error("offline") }
            if(signedIn) names=mapOf("main" to "Original")
            menu = { tab,dismiss,send ->
                DeviceMenu(runtime,store,this,tab,dismiss,send) { _,_ -> error("no install while saving") }
            }
        }
        setContent { TradingTheme { CommunityLayoutButton(actions,"main") } }
        onNodeWithTag("chart-layout-settings").performClick()
        waitUntil(timeoutMillis=5000) { onAllNodes(hasTestTag("device-save") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("device-save").performClick()
        onNodeWithTag("device-name").performTextReplacement("Local")
        onNodeWithTag("device-confirm").performClick()
        waitUntil(timeoutMillis=5000) { onAllNodesWithTag("device-layout-menu").fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("Local"),store.names())
        assertEquals("Local",store.links()["main"])
        assertEquals(if(signedIn) "Original" else null,actions.names["main"])
        assertEquals(0,cloud)
        assertEquals(1,sessions)
    }
    @Test fun loggedOutSave() = saveUi(false)
    @Test fun signedInSave() = saveUi(true)
}
